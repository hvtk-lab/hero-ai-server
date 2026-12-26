package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.seeding.deriveSpecialRole
import io.github.hvtklab.heroai.server.logging.DiagLog

/**
 * Read-only shadow reconciliation comparing [DayTickEvent] native observations
 * against persisted simulation rows without mutating DB state or gameplay.
 *
 * TODO(post-#27): Remove this DEBUG-only shadow reconciler once v1.3 native reconciliation stabilizes in production.
 *
 * Follows TD-0002 completeness rules:
 * - Null/unavailable maps are never treated as empty or absent.
 * - Absent outgoing levels on `SWORN_BOND` pairs are counted as valid native exceptions.
 * - NPC-NPC diffs are evaluated per exact direction (`owner -> partner`) when [includesNpcPairs] is true.
 */
internal fun DayTickEvent.reconcileNativeSocialShadow(
    playerId: HeroId,
    existing: Map<HeroPair, Relationship>,
    includesNpcPairs: Boolean,
    maxDetails: Int = 20,
    report: (String) -> Unit,
) {
    if (heroes.none { it.nativeSocial != null }) return

    val byId = heroes.associateBy { it.heroId }
    val deceased = deceasedHeroIds
    fun isDeceased(heroId: HeroId): Boolean =
        if (deceased != null) heroId in deceased else heroId !in byId
    val trackedSpecialRoles = setOf(
        SpecialRelationType.SPOUSE,
        SpecialRelationType.BELOVED,
        SpecialRelationType.LOVER,
        SpecialRelationType.SWORN_BOND,
    )
    var staleSpouseDead = 0
    var staleSpouseAbsent = 0
    var staleLoverDead = 0
    var staleLoverAbsent = 0
    var staleSwornDead = 0
    var staleSwornAbsent = 0
    var nativeDeadSpouse = 0
    var missingNativeSpecial = 0
    var playerTypeDiffs = 0
    var playerLevelDiffs = 0
    var playerMetricsDiffs = 0
    var playerMissingInDb = 0
    var npcNegativeMissing = 0
    var npcNegativeDrift = 0
    var npcPositiveDrift = 0
    var npcLevelDiffs = 0
    var npcSwornNoLevelValid = 0
    var detailsEmitted = 0

    fun detail(vararg fields: Pair<String, Any?>) {
        if (detailsEmitted >= maxDetails) return
        detailsEmitted++
        report(DiagLog.line("native_social_shadow_diff", "gameDay" to date.gameDay, *fields))
    }

    // 1. Check persisted special bonds (SPOUSE/BELOVED/LOVER/SWORN_BOND) against live roster & complete specialRelations.
    for ((pair, rel) in existing) {
        val expectedRole = rel.specialRole ?: continue
        if (expectedRole !in trackedSpecialRoles) continue
        val involvesPlayer = pair.heroA == playerId || pair.heroB == playerId
        if (!includesNpcPairs && !involvesPlayer) continue

        val aDead = isDeceased(pair.heroA)
        val bDead = isDeceased(pair.heroB)
        val aSpecial = byId[pair.heroA]?.nativeSocial?.specialRelations
        val bSpecial = byId[pair.heroB]?.nativeSocial?.specialRelations

        if (aDead && bDead) continue

        val isDeadPartner = aDead || bDead
        val (ownerId, partnerId, ownerSpecial) = when {
            aDead -> Triple(pair.heroB, pair.heroA, bSpecial)
            bDead -> Triple(pair.heroA, pair.heroB, aSpecial)
            else -> Triple(pair.heroA, pair.heroB, aSpecial)
        }

        val confirmedAbsentOrDifferent = if (isDeadPartner) {
            ownerSpecial != null && ownerSpecial[partnerId] != expectedRole
        } else {
            val available = listOfNotNull(
                aSpecial?.let { it[pair.heroB] != expectedRole },
                bSpecial?.let { it[pair.heroA] != expectedRole },
            )
            available.isNotEmpty() && available.all { it }
        }

        if (!confirmedAbsentOrDifferent) continue

        val nativeRoleLabel = when {
            isDeadPartner -> ownerSpecial?.get(partnerId)?.name ?: "absent"
            else -> (aSpecial?.get(pair.heroB) ?: bSpecial?.get(pair.heroA))?.name ?: "absent"
        }
        when (expectedRole) {
            SpecialRelationType.SPOUSE -> if (isDeadPartner) staleSpouseDead++ else staleSpouseAbsent++
            SpecialRelationType.BELOVED, SpecialRelationType.LOVER -> if (isDeadPartner) staleLoverDead++ else staleLoverAbsent++
            SpecialRelationType.SWORN_BOND -> if (isDeadPartner) staleSwornDead++ else staleSwornAbsent++
            else -> Unit
        }
        val kind = "stale_${expectedRole.name.lowercase()}_${if (isDeadPartner) "dead" else "absent"}"
        detail(
            "kind" to kind,
            "owner" to ownerId.value,
            "partner" to partnerId.value,
            "dbRole" to expectedRole.name,
            "nativeRole" to nativeRoleLabel,
        )
    }

    // 2. Check live native special roles missing or mismatched in working DB (deduplicated per unordered pair),
    // and track native SPOUSE entries whose partner is absent from the live roster (deceased historical spouse).
    val checkedSpecialPairs = hashSetOf<HeroPair>()
    val checkedDeadSpousePairs = hashSetOf<HeroPair>()
    for (hero in heroes) {
        val special = hero.nativeSocial?.specialRelations ?: continue
        for ((partnerId, role) in special) {
            if (role !in trackedSpecialRoles) continue
            if (partnerId == hero.heroId) continue
            val pair = HeroPair.of(hero.heroId, partnerId)
            val involvesPlayer = pair.heroA == playerId || pair.heroB == playerId
            if (!includesNpcPairs && !involvesPlayer) continue
            if (role == SpecialRelationType.SPOUSE && isDeceased(partnerId) && checkedDeadSpousePairs.add(pair)) {
                nativeDeadSpouse++
                detail(
                    "kind" to "native_dead_spouse",
                    "owner" to hero.heroId.value,
                    "partner" to partnerId.value,
                    "nativeRole" to role.name,
                    "dbRole" to (existing[pair]?.specialRole?.name ?: "absent"),
                )
            }
            if (!checkedSpecialPairs.add(pair)) continue
            if (role == SpecialRelationType.SPOUSE && isDeceased(partnerId)) continue
            val current = existing[pair]
            if (current?.specialRole == role) continue
            missingNativeSpecial++
            detail(
                "kind" to "missing_native_special",
                "owner" to hero.heroId.value,
                "partner" to partnerId.value,
                "nativeRole" to role.name,
                "dbRole" to (current?.specialRole?.name ?: "absent"),
            )
        }
    }

    // 3. Check player-pair native observation vs working DB.
    for (hero in heroes) {
        if (hero.heroId == playerId) continue
        val nativePlayer = hero.nativeSocial?.playerRelationship ?: continue
        val nativeRole = nativePlayer.deriveSpecialRole(hero.nativeSocial?.specialRelations?.get(playerId))
        val nativeStage = nativePlayer.stage.stage
        val pair = HeroPair.of(playerId, hero.heroId)
        val current = existing[pair]
        if (current == null) {
            if (nativeRole != null || (nativeStage != null && nativeStage != RelationStage.NONE) || nativePlayer.total != 0) {
                playerMissingInDb++
                detail(
                    "kind" to "player_missing_in_db",
                    "owner" to hero.heroId.value,
                    "nativeRole" to (nativeRole?.name ?: "NONE"),
                    "nativeStage" to (nativeStage?.name ?: "UNKNOWN"),
                    "nativeLevel" to (nativePlayer.level.level?.tier ?: nativePlayer.level.unknownCode),
                )
            }
            continue
        }
        if (current.specialRole != nativeRole || (nativeStage != null && current.aToB.stage != nativeStage)) {
            playerTypeDiffs++
            detail(
                "kind" to "player_role_or_stage_diff",
                "owner" to hero.heroId.value,
                "nativeRole" to (nativeRole?.name ?: "NONE"),
                "dbRole" to (current.specialRole?.name ?: "NONE"),
                "nativeStage" to (nativeStage?.name ?: "UNKNOWN"),
                "dbStage" to current.aToB.stage.name,
            )
        }
        nativePlayer.level.level?.let { nativeLevel ->
            val dbLevel = FriendshipStages.pointsToLevel(current.metrics.total, current.aToB.stage, current.specialRole)
            if (dbLevel != nativeLevel.tier) {
                playerLevelDiffs++
                detail(
                    "kind" to "player_level_diff",
                    "owner" to hero.heroId.value,
                    "nativeLevel" to nativeLevel.tier,
                    "dbLevel" to dbLevel,
                )
            }
        }
        val nativeMetrics = RelationMetrics(
            favor = nativePlayer.metrics.favor,
            respect = nativePlayer.metrics.respect,
            gratitude = nativePlayer.metrics.gratitude,
            approval = nativePlayer.metrics.approval,
        )
        if (current.metrics != nativeMetrics) {
            playerMetricsDiffs++
        }
    }

    // 4. Check NPC-NPC directed outgoing levels vs working DB when full bond set is loaded.
    if (includesNpcPairs) {
        for (hero in heroes) {
            if (hero.heroId == playerId) continue
            val outgoing = hero.nativeSocial?.outgoingLevels ?: continue
            for ((partnerId, nativeLevel) in outgoing) {
                if (partnerId == playerId || partnerId == hero.heroId || isDeceased(partnerId)) continue
                val known = nativeLevel.level ?: continue
                if (known == io.github.hvtklab.heroai.contract.social.model.RelationLevel.UNACQUAINTED) continue
                val current = existing[HeroPair.of(hero.heroId, partnerId)]
                if (current == null) {
                    if (known.tier < 0) {
                        npcNegativeMissing++
                        npcLevelDiffs++
                        detail(
                            "kind" to "npc_negative_missing",
                            "owner" to hero.heroId.value,
                            "partner" to partnerId.value,
                            "nativeLevel" to known.tier,
                            "dbLevel" to "absent",
                        )
                    }
                    continue
                }
                if (current.specialRole == SpecialRelationType.SWORN_BOND) continue
                val directedLevel = current.stanceOf(hero.heroId).level.tier
                if (directedLevel != known.tier) {
                    npcLevelDiffs++
                    when {
                        known.tier < 0 && directedLevel >= 0 -> {
                            npcNegativeMissing++
                            detail(
                                "kind" to "npc_negative_missing",
                                "owner" to hero.heroId.value,
                                "partner" to partnerId.value,
                                "nativeLevel" to known.tier,
                                "dbLevel" to directedLevel,
                            )
                        }
                        known.tier < 0 -> {
                            npcNegativeDrift++
                            detail(
                                "kind" to "npc_negative_drift",
                                "owner" to hero.heroId.value,
                                "partner" to partnerId.value,
                                "nativeLevel" to known.tier,
                                "dbLevel" to directedLevel,
                            )
                        }
                        else -> npcPositiveDrift++
                    }
                }
            }
        }
        for ((pair, rel) in existing) {
            if (rel.specialRole != SpecialRelationType.SWORN_BOND) continue
            if (pair.heroA == playerId || pair.heroB == playerId) continue
            val aOutgoing = byId[pair.heroA]?.nativeSocial?.outgoingLevels
            val bOutgoing = byId[pair.heroB]?.nativeSocial?.outgoingLevels
            if (aOutgoing != null && pair.heroB !in aOutgoing) npcSwornNoLevelValid++
            if (bOutgoing != null && pair.heroA !in bOutgoing) npcSwornNoLevelValid++
        }
    }

    report(
        DiagLog.line(
            "native_social_shadow",
            "gameDay" to date.gameDay,
            "scope" to if (includesNpcPairs) "all" else "player_only",
            "staleSpouseDead" to staleSpouseDead,
            "staleSpouseAbsent" to staleSpouseAbsent,
            "staleLoverDead" to staleLoverDead,
            "staleLoverAbsent" to staleLoverAbsent,
            "staleSwornDead" to staleSwornDead,
            "staleSwornAbsent" to staleSwornAbsent,
            "nativeDeadSpouse" to nativeDeadSpouse,
            "missingNativeSpecial" to missingNativeSpecial,
            "playerMissingInDb" to playerMissingInDb,
            "playerTypeDiffs" to playerTypeDiffs,
            "playerLevelDiffs" to playerLevelDiffs,
            "playerMetricsDiffs" to playerMetricsDiffs,
            "npcNegativeMissing" to npcNegativeMissing,
            "npcNegativeDrift" to npcNegativeDrift,
            "npcPositiveDrift" to npcPositiveDrift,
            "npcLevelDiffs" to npcLevelDiffs,
            "npcSwornNoLevelValid" to npcSwornNoLevelValid,
            "detailsEmitted" to detailsEmitted,
        ),
    )
}
