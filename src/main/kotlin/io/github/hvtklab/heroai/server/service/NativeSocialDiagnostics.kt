package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.seeding.claimsToward
import io.github.hvtklab.heroai.server.domain.social.seeding.deriveBond
import io.github.hvtklab.heroai.server.logging.DiagLog
import org.slf4j.Logger

internal object NativeSocialDiagnostics {
    fun observe(event: DayTickEvent, playerId: HeroId, log: Logger) {
        if (event.heroes.firstOrNull { it.heroId == playerId }?.nativeSocial?.playerRelationship != null) {
            log.warn(DiagLog.line("unexpected_native_observation", "gameDay" to event.date.gameDay, "reason" to "player_self_relationship"))
        }
        if (log.isDebugEnabled) event.reportNativeSocialObservations(playerId) { log.debug(it) }
    }

    fun compare(
        event: DayTickEvent,
        playerId: HeroId,
        relationships: Map<HeroPair, Relationship>,
        includesNpcPairs: Boolean,
        log: Logger,
    ) {
        if (log.isDebugEnabled) {
            event.reportNativeSocialDiff(playerId, relationships, includesNpcPairs) { log.debug(it) }
        }
    }
}


/**
 * Read-only DEBUG shadow diagnostics comparing [DayTickEvent] native observations
 * against persisted simulation rows without mutating DB state or gameplay (`#81`).
 */
internal fun DayTickEvent.reportNativeSocialDiff(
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
        deceased != null && heroId in deceased

    var staleSpouseDead = 0
    var staleSpouseAbsent = 0
    var staleLoverDead = 0
    var staleLoverAbsent = 0
    var staleSwornDead = 0
    var staleSwornAbsent = 0
    var nativeDeadSpouse = 0
    var missingNativeBond = 0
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
        report(DiagLog.line("native_social_diff", "gameDay" to date.gameDay, *fields))
    }

    for ((pair, rel) in existing) {
        val expectedBond = rel.bond ?: continue
        val involvesPlayer = pair.heroA == playerId || pair.heroB == playerId
        if (!includesNpcPairs && !involvesPlayer) continue

        val aDead = isDeceased(pair.heroA)
        val bDead = isDeceased(pair.heroB)
        if (aDead && bDead) continue

        val aBonds = byId[pair.heroA]?.nativeSocial?.bonds
        val bBonds = byId[pair.heroB]?.nativeSocial?.bonds
        val aClaims = aBonds?.claimsToward(pair.heroB)
        val bClaims = bBonds?.claimsToward(pair.heroA)

        val isDeadPartner = aDead || bDead
        val (ownerId, partnerId, ownerClaims) = when {
            aDead -> Triple(pair.heroB, pair.heroA, bClaims)
            bDead -> Triple(pair.heroA, pair.heroB, aClaims)
            else -> Triple(pair.heroA, pair.heroB, aClaims)
        }

        val confirmedAbsentOrDifferent = if (isDeadPartner) {
            ownerClaims != null && expectedBond !in ownerClaims
        } else {
            val aComplete = aBonds != null && aBonds.sworn != null && aBonds.romance != null && aBonds.spouse != null
            val bComplete = bBonds != null && bBonds.sworn != null && bBonds.romance != null && bBonds.spouse != null
            aComplete && bComplete && expectedBond !in aClaims.orEmpty() && expectedBond !in bClaims.orEmpty()
        }

        if (!confirmedAbsentOrDifferent) continue

        val nativeBondLabel = RomanticBondPolicy.selectWinningBond(
            if (isDeadPartner) ownerClaims.orEmpty() else aClaims.orEmpty() + bClaims.orEmpty(),
        )?.name ?: "absent"
        when (expectedBond) {
            BondType.SPOUSE -> if (isDeadPartner) staleSpouseDead++ else staleSpouseAbsent++
            BondType.BELOVED, BondType.LOVER -> if (isDeadPartner) staleLoverDead++ else staleLoverAbsent++
            BondType.SWORN_BOND -> if (isDeadPartner) staleSwornDead++ else staleSwornAbsent++
        }
        detail(
            "kind" to "stale_${expectedBond.name.lowercase()}_${if (isDeadPartner) "dead" else "absent"}",
            "owner" to ownerId.value,
            "partner" to partnerId.value,
            "dbBond" to expectedBond.name,
            "nativeBond" to nativeBondLabel,
        )
    }

    val checkedPairs = hashSetOf<HeroPair>()
    val checkedDeadSpousePairs = hashSetOf<HeroPair>()
    for (hero in heroes) {
        val bonds = hero.nativeSocial?.bonds ?: continue
        val partnerClaims = linkedMapOf<HeroId, MutableSet<BondType>>()
        bonds.sworn?.forEach { if (it != hero.heroId) partnerClaims.getOrPut(it) { linkedSetOf() }.add(BondType.SWORN_BOND) }
        bonds.romance?.forEach { (id, b) -> if (id != hero.heroId) partnerClaims.getOrPut(id) { linkedSetOf() }.add(b) }
        bonds.spouse?.forEach { if (it != hero.heroId) partnerClaims.getOrPut(it) { linkedSetOf() }.add(BondType.SPOUSE) }

        for ((partnerId, claims) in partnerClaims) {
            val winning = RomanticBondPolicy.selectWinningBond(claims) ?: continue
            val pair = HeroPair.of(hero.heroId, partnerId)
            val involvesPlayer = pair.heroA == playerId || pair.heroB == playerId
            if (!includesNpcPairs && !involvesPlayer) continue
            if (winning == BondType.SPOUSE && isDeceased(partnerId) && checkedDeadSpousePairs.add(pair)) {
                nativeDeadSpouse++
                detail(
                    "kind" to "native_dead_spouse",
                    "owner" to hero.heroId.value,
                    "partner" to partnerId.value,
                    "nativeBond" to winning.name,
                    "dbBond" to (existing[pair]?.bond?.name ?: "absent"),
                )
            }
            if (!checkedPairs.add(pair)) continue
            if (winning == BondType.SPOUSE && isDeceased(partnerId)) continue
            val current = existing[pair]
            if (current?.bond == winning) continue
            missingNativeBond++
            detail(
                "kind" to "missing_native_bond",
                "owner" to hero.heroId.value,
                "partner" to partnerId.value,
                "nativeBond" to winning.name,
                "dbBond" to (current?.bond?.name ?: "absent"),
            )
        }
    }

    for (hero in heroes) {
        if (hero.heroId == playerId) continue
        val nativePlayer = hero.nativeSocial?.playerRelationship ?: continue
        val winningBond = RomanticBondPolicy.selectWinningBond(hero.nativeSocial?.bonds?.claimsToward(playerId).orEmpty())
        val nativeBond = nativePlayer.deriveBond(winningBond)
        val nativeStage = nativePlayer.stage.stage
        val pair = HeroPair.of(playerId, hero.heroId)
        val current = existing[pair]
        if (current == null) {
            if (nativeBond != null || (nativeStage != null && nativeStage != RelationStage.NONE) || nativePlayer.total != 0) {
                playerMissingInDb++
                detail(
                    "kind" to "player_missing_in_db",
                    "owner" to hero.heroId.value,
                    "nativeBond" to (nativeBond?.name ?: "NONE"),
                    "nativeStage" to (nativeStage?.name ?: "UNKNOWN"),
                    "nativeLevel" to (nativePlayer.level.level?.tier ?: nativePlayer.level.unknownCode),
                )
            }
            continue
        }
        if (current.bond != nativeBond || (nativeStage != null && current.aToB.stage != nativeStage)) {
            playerTypeDiffs++
            detail(
                "kind" to "player_bond_or_stage_diff",
                "owner" to hero.heroId.value,
                "nativeBond" to (nativeBond?.name ?: "NONE"),
                "dbBond" to (current.bond?.name ?: "NONE"),
                "nativeStage" to (nativeStage?.name ?: "UNKNOWN"),
                "dbStage" to current.aToB.stage.name,
            )
        }
        nativePlayer.level.level?.let { nativeLevel ->
            val dbLevel = current.level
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
        if (current.metrics != nativeMetrics) playerMetricsDiffs++
    }

    if (includesNpcPairs) {
        for (hero in heroes) {
            if (hero.heroId == playerId) continue
            val outgoing = hero.nativeSocial?.outgoingLevels ?: continue
            for ((partnerId, nativeLevel) in outgoing) {
                if (partnerId == playerId || partnerId == hero.heroId || isDeceased(partnerId)) continue
                val known = nativeLevel.level ?: continue
                if (known == RelationLevel.UNACQUAINTED) continue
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
                if (current.bond == BondType.SWORN_BOND) continue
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
            if (rel.bond != BondType.SWORN_BOND) continue
            if (pair.heroA == playerId || pair.heroB == playerId) continue
            val aOutgoing = byId[pair.heroA]?.nativeSocial?.outgoingLevels
            val bOutgoing = byId[pair.heroB]?.nativeSocial?.outgoingLevels
            if (aOutgoing != null && pair.heroB !in aOutgoing) npcSwornNoLevelValid++
            if (bOutgoing != null && pair.heroA !in bOutgoing) npcSwornNoLevelValid++
        }
    }

    report(
        DiagLog.line(
            "native_social_diagnostics",
            "gameDay" to date.gameDay,
            "scope" to if (includesNpcPairs) "all" else "player_only",
            "staleSpouseDead" to staleSpouseDead,
            "staleSpouseAbsent" to staleSpouseAbsent,
            "staleLoverDead" to staleLoverDead,
            "staleLoverAbsent" to staleLoverAbsent,
            "staleSwornDead" to staleSwornDead,
            "staleSwornAbsent" to staleSwornAbsent,
            "nativeDeadSpouse" to nativeDeadSpouse,
            "missingNativeBond" to missingNativeBond,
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
