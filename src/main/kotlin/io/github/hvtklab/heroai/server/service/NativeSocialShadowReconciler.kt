package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.server.domain.social.model.RelationType
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.deriveServerRelationType
import io.github.hvtklab.heroai.server.logging.DiagLog

/**
 * Read-only shadow reconciliation comparing [DayTickEvent] native observations
 * against persisted simulation rows without mutating DB state or gameplay.
 *
 * Follows TD-0002 completeness rules:
 * - Null/unavailable maps are never treated as empty or absent.
 * - Absent outgoing levels on `SWORN_BOND` pairs are counted as valid native exceptions.
 * - NPC-NPC diffs are evaluated only when [includesNpcPairs] is true (full bond map loaded).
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
    val trackedSpecialTypes = setOf(RelationType.SPOUSE, RelationType.BELOVED, RelationType.LOVER, RelationType.SWORN_BOND)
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
    var npcLevelDiffs = 0
    var npcSwornNoLevelValid = 0
    var detailsEmitted = 0

    fun detail(vararg fields: Pair<String, Any?>) {
        if (detailsEmitted >= maxDetails) return
        detailsEmitted++
        report(DiagLog.line("native_social_shadow_diff", "gameDay" to date.gameDay, *fields))
    }

    // 1. Check persisted special bonds (SPOUSE/LOVER/SWORN_BOND) against live roster & complete specialRelations.
    for ((pair, rel) in existing) {
        if (rel.type !in trackedSpecialTypes) continue
        val expectedRole = rel.type.toSpecialRole() ?: continue
        val involvesPlayer = pair.heroA == playerId || pair.heroB == playerId
        if (!includesNpcPairs && !involvesPlayer) continue

        val aAlive = pair.heroA in byId
        val bAlive = pair.heroB in byId
        val aSpecial = byId[pair.heroA]?.nativeSocial?.specialRelations
        val bSpecial = byId[pair.heroB]?.nativeSocial?.specialRelations

        if (!aAlive && !bAlive) continue

        val isDeadPartner = !aAlive || !bAlive
        val (ownerId, partnerId, ownerSpecial) = when {
            !aAlive -> Triple(pair.heroB, pair.heroA, bSpecial)
            !bAlive -> Triple(pair.heroA, pair.heroB, aSpecial)
            else -> Triple(pair.heroA, pair.heroB, aSpecial)
        }

        val confirmedAbsentOrDifferent = if (isDeadPartner) {
            ownerSpecial != null && ownerSpecial[partnerId] != expectedRole
        } else {
            // For living pairs, flag only when every available complete map omits/mismatches the role.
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
        when (rel.type) {
            RelationType.SPOUSE -> if (isDeadPartner) staleSpouseDead++ else staleSpouseAbsent++
            RelationType.BELOVED, RelationType.LOVER -> if (isDeadPartner) staleLoverDead++ else staleLoverAbsent++
            RelationType.SWORN_BOND -> if (isDeadPartner) staleSwornDead++ else staleSwornAbsent++
            else -> Unit
        }
        val kind = "stale_${rel.type.name.lowercase()}_${if (isDeadPartner) "dead" else "absent"}"
        detail(
            "kind" to kind,
            "owner" to ownerId.value,
            "partner" to partnerId.value,
            "dbType" to rel.type.name,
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
            val expectedType = role.toRelationType() ?: continue
            if (partnerId == hero.heroId) continue
            val pair = HeroPair.of(hero.heroId, partnerId)
            val involvesPlayer = pair.heroA == playerId || pair.heroB == playerId
            if (!includesNpcPairs && !involvesPlayer) continue
            if (role == SpecialRelationType.SPOUSE && partnerId !in byId && checkedDeadSpousePairs.add(pair)) {
                nativeDeadSpouse++
                detail(
                    "kind" to "native_dead_spouse",
                    "owner" to hero.heroId.value,
                    "partner" to partnerId.value,
                    "nativeRole" to role.name,
                    "dbType" to (existing[pair]?.type?.name ?: "absent"),
                )
            }
            if (!checkedSpecialPairs.add(pair)) continue
            val current = existing[pair]
            if (current?.type == expectedType) continue
            missingNativeSpecial++
            detail(
                "kind" to "missing_native_special",
                "owner" to hero.heroId.value,
                "partner" to partnerId.value,
                "nativeRole" to role.name,
                "dbType" to (current?.type?.name ?: "absent"),
            )
        }
    }

    // 3. Check player-pair native observation vs working DB.
    for (hero in heroes) {
        if (hero.heroId == playerId) continue
        val nativePlayer = hero.nativeSocial?.playerRelationship ?: continue
        val nativeType = nativePlayer.deriveServerRelationType(hero.nativeSocial?.specialRelations?.get(playerId))
        val pair = HeroPair.of(playerId, hero.heroId)
        val current = existing[pair]
        if (current == null) {
            if (nativeType != RelationType.STRANGER) {
                playerMissingInDb++
                detail(
                    "kind" to "player_missing_in_db",
                    "owner" to hero.heroId.value,
                    "nativeType" to nativeType.name,
                    "nativeLevel" to (nativePlayer.level.level?.tier ?: nativePlayer.level.unknownCode),
                )
            }
            continue
        }
        if (current.type != nativeType) {
            playerTypeDiffs++
            detail(
                "kind" to "player_type_diff",
                "owner" to hero.heroId.value,
                "nativeType" to nativeType.name,
                "dbType" to current.type.name,
            )
        }
        nativePlayer.level.level?.let { nativeLevel ->
            val dbLevel = FriendshipStages.pointsToLevel(current.metrics.total)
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

    // 4. Check NPC-NPC outgoing levels vs working DB when full bond set is loaded.
    if (includesNpcPairs) {
        for (hero in heroes) {
            if (hero.heroId == playerId) continue
            val outgoing = hero.nativeSocial?.outgoingLevels ?: continue
            for ((partnerId, nativeLevel) in outgoing) {
                if (partnerId == playerId || partnerId == hero.heroId || partnerId !in byId) continue
                val current = existing[HeroPair.of(hero.heroId, partnerId)] ?: continue
                if (current.type == RelationType.SWORN_BOND) continue
                val known = nativeLevel.level ?: continue
                if (current.level != known.tier) {
                    npcLevelDiffs++
                }
            }
        }
        for ((pair, rel) in existing) {
            if (rel.type != RelationType.SWORN_BOND) continue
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
            "npcLevelDiffs" to npcLevelDiffs,
            "npcSwornNoLevelValid" to npcSwornNoLevelValid,
            "detailsEmitted" to detailsEmitted,
        ),
    )
}

private fun RelationType.toSpecialRole(): SpecialRelationType? = when (this) {
    RelationType.SPOUSE -> SpecialRelationType.SPOUSE
    RelationType.BELOVED -> SpecialRelationType.BELOVED
    RelationType.LOVER -> SpecialRelationType.LOVER
    RelationType.SWORN_BOND -> SpecialRelationType.SWORN_BOND
    else -> null
}

private fun SpecialRelationType.toRelationType(): RelationType? = when (this) {
    SpecialRelationType.SPOUSE -> RelationType.SPOUSE
    SpecialRelationType.BELOVED -> RelationType.BELOVED
    SpecialRelationType.LOVER -> RelationType.LOVER
    SpecialRelationType.SWORN_BOND -> RelationType.SWORN_BOND
    else -> null
}
