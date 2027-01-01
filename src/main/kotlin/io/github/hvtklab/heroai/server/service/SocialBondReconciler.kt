package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationPath
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.memory.journalDetail
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceType
import io.github.hvtklab.heroai.server.domain.social.model.JournalMessages
import io.github.hvtklab.heroai.server.domain.social.model.MajorEventMemory
import io.github.hvtklab.heroai.server.domain.social.model.RomanceObservation
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.domain.social.model.isRomantic
import io.github.hvtklab.heroai.server.domain.social.model.observeRomanceToward
import io.github.hvtklab.heroai.server.domain.social.model.priorityRank
import io.github.hvtklab.heroai.server.infra.database.entity.BondEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import io.github.hvtklab.heroai.server.logging.DiagLog

internal data class SocialBondEnding(
    val id: Long,
    val endReason: SocialBondEndReason,
    val endedDay: Int,
)

internal data class SocialBondConfirmation(
    val id: Long,
    val confirmedDay: Int,
)

internal data class SocialBondSyncDiff(
    val inserts: List<SocialBondEntity> = emptyList(),
    val endings: List<SocialBondEnding> = emptyList(),
    val confirmations: List<SocialBondConfirmation> = emptyList(),
    val memories: List<MajorEventMemory> = emptyList(),
    val conflictLogs: List<String> = emptyList(),
    val blocked: Boolean = false,
) {
    val isEmpty: Boolean
        get() = inserts.isEmpty() && endings.isEmpty() && confirmations.isEmpty() && memories.isEmpty()
}

/**
 * Single policy selecting the winning mutable bond from competing claims (`#81`, D12).
 *
 * Priority: `SPOUSE > BELOVED > LOVER > SWORN_BOND`. Directly observed romantic labels are never
 * silently overwritten.
 */
internal object RomanticBondPolicy {
    fun selectWinningBond(claims: Collection<BondType>): BondType? =
        claims.maxByOrNull { it.priorityRank() }
}

/**
 * Order-independent canonical-pair reconciler replacing `SpecialRelationReconciler` (`#81`, D12/D15/D16/D18).
 *
 * Guarantees:
 * - Reads directed `LIVE` bond edges and coverage separately from family evidence (B02).
 * - Never fabricates reverse observations (B06).
 * - Requires confirmed bilateral absence across relevant slots before ending an active bond (B07, C03).
 * - Missing from roster does NOT imply death; only explicit `deceasedHeroIds` triggers `PARTNER_DIED` (C03, C04).
 * - Competing claims resolve by `SPOUSE > BELOVED > LOVER > SWORN_BOND`, logging conflicts without `DIVORCED` (B04, B05).
 * - `UNVERIFIED` (`LEGACY`) episodes are never overwritten in place; confirmation or removal ends the `UNVERIFIED`
 *   episode so rewind preserves prior uncertainty (C06).
 * - At most one non-reverted `ACTIVE` episode exists per canonical pair (C01).
 */
internal object SocialBondReconciler {
    fun reconcile(
        campaignKey: String,
        playerHeroId: HeroId,
        gameDay: Int,
        heroes: List<HeroSnapshot>,
        existingEpisodes: List<SocialBondEntity>,
        pendingBondPairs: Set<HeroPair> = emptySet(),
        deceasedHeroIds: Set<HeroId>? = null,
        protectedKinshipPairs: Set<HeroPair> = emptySet(),
    ): SocialBondSyncDiff {
        if (heroes.isEmpty() && existingEpisodes.isEmpty()) return SocialBondSyncDiff()

        val heroById = heroes.associateBy { it.heroId }
        fun isConfirmedDeceased(heroId: HeroId): Boolean =
            deceasedHeroIds != null && heroId in deceasedHeroIds

        val nonReverted = existingEpisodes.filter { !it.isReverted }
        val activeByPair = linkedMapOf<HeroPair, SocialBondEntity>()
        val unverifiedByPair = linkedMapOf<HeroPair, SocialBondEntity>()
        val allByPair = linkedMapOf<HeroPair, MutableList<SocialBondEntity>>()
        for (ep in nonReverted) {
            val pair = HeroPair.of(HeroId(ep.heroAId), HeroId(ep.heroBId))
            allByPair.getOrPut(pair) { mutableListOf() }.add(ep)
            when (ep.status) {
                SocialBondStatus.ACTIVE -> activeByPair[pair] = ep
                SocialBondStatus.UNVERIFIED -> unverifiedByPair[pair] = ep
                SocialBondStatus.ENDED -> Unit
            }
        }

        // Only current native observations can confirm presence or absence.
        val claimsByPair = linkedMapOf<HeroPair, MutableSet<BondType>>()
        val unclassifiedRomancePairs = hashSetOf<HeroPair>()
        fun claim(owner: HeroId, target: HeroId, bond: BondType) {
            if (owner == target) return
            val pair = HeroPair.of(owner, target)
            claimsByPair.getOrPut(pair) { linkedSetOf() }.add(bond)
        }
        for (hero in heroes) {
            val owner = hero.heroId
            val bonds = hero.nativeSocial?.bonds ?: continue
            for (target in bonds.sworn.orEmpty()) claim(owner, target, BondType.SWORN_BOND)
            for ((target, type) in bonds.romance.orEmpty()) claim(owner, target, type)
            for (target in bonds.unclassifiedRomance.orEmpty()) {
                if (target != owner) unclassifiedRomancePairs += HeroPair.of(owner, target)
            }
            for (target in bonds.spouse.orEmpty()) claim(owner, target, BondType.SPOUSE)
        }

        // Observe player stage bonds when explicit (never ends rows on its own).
        for (hero in heroes) {
            if (hero.heroId == playerHeroId) continue
            val stageBond = hero.nativeSocial?.playerRelationship?.stage?.stage?.toBondOrNull() ?: continue
            claim(hero.heroId, playerHeroId, stageBond)
        }

        fun confirmsAbsence(owner: HeroId, target: HeroId, slot: BondEvidenceSlot): Boolean {
            val observed = heroById[owner]?.nativeSocial?.bonds ?: return false
            return when (slot) {
                BondEvidenceSlot.SWORN -> observed.sworn?.let { target !in it } == true
                BondEvidenceSlot.ROMANCE -> observed.romance?.let {
                    target !in it && target !in observed.unclassifiedRomance.orEmpty()
                } == true
                BondEvidenceSlot.SPOUSE -> observed.spouse?.let { target !in it } == true
            }
        }

        fun slotFor(bond: BondType): BondEvidenceSlot = when (bond) {
            BondType.SWORN_BOND -> BondEvidenceSlot.SWORN
            BondType.BELOVED, BondType.LOVER -> BondEvidenceSlot.ROMANCE
            BondType.SPOUSE -> BondEvidenceSlot.SPOUSE
        }

        fun confirmsAbsenceForPair(pair: HeroPair, bond: BondType): Boolean {
            val a = pair.heroA
            val b = pair.heroB
            val slot = slotFor(bond)
            if ((bond == BondType.BELOVED || bond == BondType.LOVER) && pair in unclassifiedRomancePairs) {
                return false
            }
            val aClear = confirmsAbsence(a, b, slot)
            val bClear = confirmsAbsence(b, a, slot)
            if (bond == BondType.BELOVED || bond == BondType.LOVER) {
                // Confirming absence of an unmarried romance also requires confirming no promotion to spouse.
                val aNoSpouse = confirmsAbsence(a, b, BondEvidenceSlot.SPOUSE)
                val bNoSpouse = confirmsAbsence(b, a, BondEvidenceSlot.SPOUSE)
                return aClear && bClear && aNoSpouse && bNoSpouse
            }
            return aClear && bClear
        }

        fun confirmsSubtypeReplaced(pair: HeroPair, oldBond: BondType, newBond: BondType, rawClaims: Set<BondType>): Boolean {
            val isUnmarriedSwap = (oldBond == BondType.BELOVED && newBond == BondType.LOVER) ||
                (oldBond == BondType.LOVER && newBond == BondType.BELOVED)
            if (!isUnmarriedSwap) return false
            if (oldBond in rawClaims || BondType.SPOUSE in rawClaims || pair in unclassifiedRomancePairs) return false
            val a = pair.heroA
            val b = pair.heroB
            val heroA = heroById[pair.heroA] ?: return false
            val heroB = heroById[pair.heroB] ?: return false
            val aNoSpouse = confirmsAbsence(a, b, BondEvidenceSlot.SPOUSE)
            val bNoSpouse = confirmsAbsence(b, a, BondEvidenceSlot.SPOUSE)
            if (!aNoSpouse || !bNoSpouse) return false
            val romA = heroA.nativeSocial?.bonds.observeRomanceToward(pair.heroB)
            val romB = heroB.nativeSocial?.bonds.observeRomanceToward(pair.heroA)
            val aConfirmsNew = romA == RomanceObservation.Classified(newBond) ||
                (pair.heroB == playerHeroId && heroA.nativeSocial?.playerRelationship?.stage?.stage?.toBondOrNull() == newBond)
            val bConfirmsNew = romB == RomanceObservation.Classified(newBond) ||
                (pair.heroA == playerHeroId && heroB.nativeSocial?.playerRelationship?.stage?.stage?.toBondOrNull() == newBond)
            return aConfirmsNew && bConfirmsNew
        }

        val candidatePairs = (activeByPair.keys + unverifiedByPair.keys + claimsByPair.keys + unclassifiedRomancePairs)
            .sortedWith(compareBy({ it.heroA.value }, { it.heroB.value }))

        val inserts = mutableListOf<SocialBondEntity>()
        val endings = mutableListOf<SocialBondEnding>()
        val confirmations = mutableListOf<SocialBondConfirmation>()
        val memories = mutableListOf<MajorEventMemory>()
        val conflictLogs = mutableListOf<String>()
        val endedIds = hashSetOf<Long>()

        fun heroParam(id: HeroId): HeroParam = HeroParam(id, heroById[id]?.name ?: id.value)

        fun recordBondEndedMemory(pair: HeroPair, bond: BondType) {
            val category = if (bond == BondType.SWORN_BOND) MemoryCategory.MILESTONE else MemoryCategory.ROMANCE
            val cityId = heroById[pair.heroA]?.cityId ?: heroById[pair.heroB]?.cityId
            memories += MajorEventMemory(
                category = category,
                content = JournalMessages.bondEnded(heroParam(pair.heroA), heroParam(pair.heroB), bond),
                cityId = cityId,
                participantIds = pair.toList(),
                primaryReasonCode = MemoryReasonCode.BOND_ENDED,
                reasonDetails = listOfNotNull(
                    journalDetail("ROLE", bond.name),
                    journalDetail("REASON", SocialBondEndReason.DIVORCED.name),
                    cityId?.let { journalDetail("CITY", it.value) },
                ),
            )
        }

        fun recordMarriageMemory(pair: HeroPair) {
            val cityId = heroById[pair.heroA]?.cityId ?: heroById[pair.heroB]?.cityId
            memories += MajorEventMemory(
                category = MemoryCategory.ROMANCE,
                content = JournalMessages.npcRomance(
                    first = heroParam(pair.heroA),
                    second = heroParam(pair.heroB),
                    isMarriage = true,
                    fromLovers = true,
                ),
                cityId = cityId,
                participantIds = pair.toList(),
                primaryReasonCode = MemoryReasonCode.MARRIAGE_FORMED,
                reasonDetails = listOfNotNull(
                    journalDetail("REASON", SocialBondEndReason.SUPERSEDED.name),
                    cityId?.let { journalDetail("CITY", it.value) },
                ),
            )
        }

        fun endEpisode(
            ep: SocialBondEntity,
            reason: SocialBondEndReason,
            pair: HeroPair,
            replacementBond: BondType? = null,
        ) {
            if (ep.id > 0 && endedIds.add(ep.id)) {
                endings += SocialBondEnding(ep.id, reason, gameDay)
                when {
                    reason == SocialBondEndReason.DIVORCED -> recordBondEndedMemory(pair, ep.bondType)
                    reason == SocialBondEndReason.SUPERSEDED &&
                        ep.status == SocialBondStatus.ACTIVE &&
                        replacementBond == BondType.SPOUSE &&
                        (ep.bondType == BondType.BELOVED || ep.bondType == BondType.LOVER) ->
                        recordMarriageMemory(pair)
                }
            }
        }

        for (pair in candidatePairs) {
            if (pair in pendingBondPairs) continue

            val activeEp = activeByPair[pair]
            val unverifiedEp = unverifiedByPair[pair]
            val rawClaims = claimsByPair[pair].orEmpty()
            val winner = RomanticBondPolicy.selectWinningBond(rawClaims)
            val eitherDeceased = isConfirmedDeceased(pair.heroA) || isConfirmedDeceased(pair.heroB)

            if (rawClaims.size > 1) {
                conflictLogs += DiagLog.line(
                    "bond_claim_conflict",
                    "gameDay" to gameDay,
                    "pair" to "${pair.heroA.value}:${pair.heroB.value}",
                    "claims" to rawClaims.map { it.name }.sorted().joinToString(","),
                    "winner" to winner?.name,
                )
            }

            // Confirmed partner death closes active/unverified episodes once and records historical bond if absent.
            if (eitherDeceased) {
                if (activeEp != null) endEpisode(activeEp, SocialBondEndReason.PARTNER_DIED, pair)
                if (unverifiedEp != null) endEpisode(unverifiedEp, SocialBondEndReason.PARTNER_DIED, pair)
                if (winner != null && activeEp == null && unverifiedEp == null) {
                    val alreadyRecorded = allByPair[pair].orEmpty().any {
                        it.bondType == winner && it.status == SocialBondStatus.ENDED
                    }
                    if (!alreadyRecorded) {
                        inserts += SocialBondEntity(
                            campaignKey = campaignKey,
                            heroAId = pair.heroA.value,
                            heroBId = pair.heroB.value,
                            bondType = winner,
                            status = SocialBondStatus.ENDED,
                            source = SocialBondSource.NATIVE,
                            startedDay = gameDay,
                            endedDay = gameDay,
                            endReason = SocialBondEndReason.PARTNER_DIED,
                        )
                    }
                }
                continue
            }

            // If a verified native claim exists for this pair:
            if (winner != null) {
                // F4 & R3: Never downgrade any protected episode (ACTIVE or UNVERIFIED) on a partial/unreadable slot,
                // unless bilateral absence OR bilateral explicit subtype transition (BELOVED <-> LOVER) is confirmed.
                if (activeEp != null &&
                    winner.priorityRank() < activeEp.bondType.priorityRank() &&
                    !confirmsAbsenceForPair(pair, activeEp.bondType) &&
                    !confirmsSubtypeReplaced(pair, activeEp.bondType, winner, rawClaims)
                ) {
                    continue
                }
                if (unverifiedEp != null &&
                    winner.priorityRank() < unverifiedEp.bondType.priorityRank() &&
                    !confirmsAbsenceForPair(pair, unverifiedEp.bondType) &&
                    !confirmsSubtypeReplaced(pair, unverifiedEp.bondType, winner, rawClaims)
                ) {
                    continue
                }
                // Close any UNVERIFIED episode without mutating history so rewind restores UNVERIFIED.
                if (unverifiedEp != null) {
                    endEpisode(unverifiedEp, SocialBondEndReason.SUPERSEDED, pair, replacementBond = winner)
                }
                if (activeEp != null) {
                    if (activeEp.bondType == winner) {
                        // D23 / F8: Record first native confirmation once for SIMULATION episodes.
                        if (activeEp.source == SocialBondSource.SIMULATION &&
                            activeEp.nativeConfirmedGameDay == null &&
                            activeEp.id > 0 &&
                            winner in rawClaims
                        ) {
                            confirmations += SocialBondConfirmation(activeEp.id, gameDay)
                        }
                        continue
                    }
                    // Defer non-spouse disappearance when protected by active kinship decision.
                    if (activeEp.bondType != BondType.SPOUSE && pair in protectedKinshipPairs &&
                        !confirmsAbsenceForPair(pair, activeEp.bondType)
                    ) {
                        continue
                    }
                    endEpisode(activeEp, SocialBondEndReason.SUPERSEDED, pair, replacementBond = winner)
                }
                inserts += SocialBondEntity(
                    campaignKey = campaignKey,
                    heroAId = pair.heroA.value,
                    heroBId = pair.heroB.value,
                    bondType = winner,
                    status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.NATIVE,
                    startedDay = gameDay,
                )
                continue
            }

            // R4: Scope unclassifiedRomance protection strictly to ROMANCE (handled inside confirmsAbsenceForPair).
            // SWORN_BOND and SPOUSE evaluate their own slots independently; if SWORN_BOND ends while
            // unclassifiedRomance is present, close via SUPERSEDED rather than emitting a false DIVORCED.
            if (unverifiedEp != null && confirmsAbsenceForPair(pair, unverifiedEp.bondType)) {
                endEpisode(unverifiedEp, SocialBondEndReason.SUPERSEDED, pair)
            }
            if (activeEp != null) {
                if (activeEp.bondType != BondType.SPOUSE && pair in protectedKinshipPairs) continue
                // D23 / F8: SIMULATION bonds end on bilateral absence only after native confirmation.
                val mayEndOnNativeAbsence =
                    activeEp.source == SocialBondSource.NATIVE ||
                        (activeEp.source == SocialBondSource.SIMULATION && activeEp.nativeConfirmedGameDay != null) ||
                        (activeEp.source != SocialBondSource.SIMULATION && (pair.heroA == playerHeroId || pair.heroB == playerHeroId))
                if (mayEndOnNativeAbsence && confirmsAbsenceForPair(pair, activeEp.bondType)) {
                    val reason = if (activeEp.bondType == BondType.SWORN_BOND && pair in unclassifiedRomancePairs) {
                        SocialBondEndReason.SUPERSEDED
                    } else {
                        SocialBondEndReason.DIVORCED
                    }
                    endEpisode(activeEp, reason, pair)
                }
            }
        }

        return SocialBondSyncDiff(
            inserts = inserts,
            endings = endings,
            confirmations = confirmations,
            memories = memories,
            conflictLogs = conflictLogs,
        )
    }

    /**
     * Returns canonical pairs that previously ended a bond via [SocialBondEndReason.DIVORCED]
     * and do not currently hold an active bond.
     */
    fun severedPairs(
        existingEpisodes: List<SocialBondEntity>,
        diff: SocialBondSyncDiff = SocialBondSyncDiff(),
    ): Set<HeroPair> {
        val endedReasonById = diff.endings.associate { it.id to it.endReason }
        val activePairs = hashSetOf<HeroPair>()
        val divorcedPairs = hashSetOf<HeroPair>()

        for (ep in existingEpisodes) {
            if (ep.isReverted) continue
            val pair = HeroPair.of(HeroId(ep.heroAId), HeroId(ep.heroBId))
            val newEndReason = endedReasonById[ep.id]
            when {
                newEndReason == SocialBondEndReason.DIVORCED -> divorcedPairs += pair
                newEndReason != null -> Unit
                ep.status == SocialBondStatus.ACTIVE -> activePairs += pair
                ep.status == SocialBondStatus.ENDED && ep.endReason == SocialBondEndReason.DIVORCED ->
                    divorcedPairs += pair
            }
        }
        for (inserted in diff.inserts) {
            if (!inserted.isReverted && inserted.status == SocialBondStatus.ACTIVE) {
                activePairs += HeroPair.of(HeroId(inserted.heroAId), HeroId(inserted.heroBId))
            }
        }
        divorcedPairs.removeAll(activePairs)
        return divorcedPairs
    }

    /**
     * Plans a canonical `SIMULATION` episode for [pair], ending any prior active or unverified episode
     * before inserting the replacement in the same transaction.
     */
    fun planSimulationBond(
        campaignKey: String,
        pair: HeroPair,
        bond: BondType,
        gameDay: Int,
        existingEpisodes: List<SocialBondEntity>,
    ): SocialBondSyncDiff {
        val nonReverted = existingEpisodes.filter {
            !it.isReverted &&
                it.heroAId == pair.heroA.value &&
                it.heroBId == pair.heroB.value &&
                (it.status == SocialBondStatus.ACTIVE || it.status == SocialBondStatus.UNVERIFIED)
        }
        // F5: Never overwrite an UNVERIFIED legacy episode or downgrade a higher-priority ACTIVE bond.
        if (nonReverted.any { it.status == SocialBondStatus.UNVERIFIED }) {
            return SocialBondSyncDiff(blocked = true)
        }
        if (nonReverted.any { it.status == SocialBondStatus.ACTIVE && it.bondType.priorityRank() > bond.priorityRank() }) {
            return SocialBondSyncDiff(blocked = true)
        }
        val activeSame = nonReverted.firstOrNull { it.status == SocialBondStatus.ACTIVE && it.bondType == bond }
        if (activeSame != null && nonReverted.size == 1) return SocialBondSyncDiff()

        val endings = nonReverted
            .filter { it.id > 0 && it !== activeSame }
            .map { SocialBondEnding(it.id, SocialBondEndReason.SUPERSEDED, gameDay) }
        val inserts = if (activeSame != null) emptyList() else listOf(
            SocialBondEntity(
                campaignKey = campaignKey,
                heroAId = pair.heroA.value,
                heroBId = pair.heroB.value,
                bondType = bond,
                status = SocialBondStatus.ACTIVE,
                source = SocialBondSource.SIMULATION,
                startedDay = gameDay,
                nativeConfirmedGameDay = null,
            ),
        )
        return SocialBondSyncDiff(inserts = inserts, endings = endings)
    }

    /** Returns map of canonical pair -> effective `ACTIVE` bond type (`UNVERIFIED` excluded from gameplay rights). */
    fun effectiveActiveBonds(
        episodes: List<SocialBondEntity>,
        diff: SocialBondSyncDiff = SocialBondSyncDiff(),
    ): Map<HeroPair, BondType> {
        val endedIds = diff.endings.mapTo(hashSetOf()) { it.id }
        val result = linkedMapOf<HeroPair, BondType>()
        for (ep in episodes) {
            if (!ep.isReverted && ep.status == SocialBondStatus.ACTIVE && ep.id !in endedIds) {
                result[HeroPair.of(HeroId(ep.heroAId), HeroId(ep.heroBId))] = ep.bondType
            }
        }
        for (inserted in diff.inserts) {
            if (!inserted.isReverted && inserted.status == SocialBondStatus.ACTIVE) {
                result[HeroPair.of(HeroId(inserted.heroAId), HeroId(inserted.heroBId))] = inserted.bondType
            }
        }
        return result
    }

    /** Returns canonical pairs with an `UNVERIFIED` (`LEGACY`) episode blocking conflicting mutations. */
    fun unverifiedBonds(
        episodes: List<SocialBondEntity>,
        diff: SocialBondSyncDiff = SocialBondSyncDiff(),
    ): Map<HeroPair, BondType> {
        val endedIds = diff.endings.mapTo(hashSetOf()) { it.id }
        val result = linkedMapOf<HeroPair, BondType>()
        for (ep in episodes) {
            if (!ep.isReverted && ep.status == SocialBondStatus.UNVERIFIED && ep.id !in endedIds) {
                result[HeroPair.of(HeroId(ep.heroAId), HeroId(ep.heroBId))] = ep.bondType
            }
        }
        return result
    }

    /**
     * Unified R1b helper returning every partner hero blocked from being marked as a player Crush
     * because of an `ACTIVE` episode, an `UNVERIFIED` episode, or an active `ROMANCE_UNCLASSIFIED`
     * directed evidence edge involving [playerHeroId] in either direction.
     * Third-party romance (e.g. `Q <-> W`) never blocks `playerHeroId <-> Q`.
     */
    fun blockingPlayerCrushPartners(
        playerHeroId: HeroId,
        episodes: List<SocialBondEntity>,
        bondEdges: List<BondEvidenceEdgeEntity>,
    ): Set<HeroId> = buildSet {
        for (ep in episodes) {
            if (ep.isReverted) continue
            if (ep.status != SocialBondStatus.ACTIVE && ep.status != SocialBondStatus.UNVERIFIED) continue
            val pair = HeroPair.of(HeroId(ep.heroAId), HeroId(ep.heroBId))
            if (pair.heroA == playerHeroId) add(pair.heroB)
            else if (pair.heroB == playerHeroId) add(pair.heroA)
        }
        for (edge in bondEdges) {
            if (edge.isReverted || edge.bondType != BondEvidenceType.ROMANCE_UNCLASSIFIED) continue
            if (edge.ownerId == edge.targetId) continue
            val pair = HeroPair.of(HeroId(edge.ownerId), HeroId(edge.targetId))
            if (pair.heroA == playerHeroId) add(pair.heroB)
            else if (pair.heroB == playerHeroId) add(pair.heroA)
        }
    }

    internal fun RelationStage.toBondOrNull(): BondType? = when {
        this == RelationStage.GIRLFRIEND -> BondType.BELOVED
        this == RelationStage.LOVER -> BondType.LOVER
        this == RelationStage.COUPLE ||
            this == RelationStage.SOULMATE ||
            this == RelationStage.LOVE_UNTIL_DEATH -> BondType.SPOUSE
        path == RelationPath.SWORN_BROTHERHOOD -> BondType.SWORN_BOND
        else -> null
    }

    internal fun isProtectedRomantic(bond: BondType?): Boolean = bond?.isRomantic == true
}
