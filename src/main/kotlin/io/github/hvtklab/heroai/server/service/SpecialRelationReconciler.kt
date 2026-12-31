package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationPath
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.memory.journalDetail
import io.github.hvtklab.heroai.server.domain.social.model.JournalMessages
import io.github.hvtklab.heroai.server.domain.social.model.MajorEventMemory
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationSource
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationStatus
import io.github.hvtklab.heroai.server.infra.database.entity.SpecialRelationEntity

internal data class SpecialRelationEnding(
    val id: Long,
    val endReason: SpecialRelationEndReason,
    val endedDay: Int,
)

internal data class SpecialRelationSyncDiff(
    val inserts: List<SpecialRelationEntity> = emptyList(),
    val endings: List<SpecialRelationEnding> = emptyList(),
    val memories: List<MajorEventMemory> = emptyList(),
) {
    val isEmpty: Boolean
        get() = inserts.isEmpty() && endings.isEmpty() && memories.isEmpty()
}

/**
 * Reconciles directed native special relations (blood kinship + mutable bonds) against the
 * `special_relations` table while obeying TD-0002 completeness and pending-command guards:
 * - Unavailable (`null`) `specialRelations` maps never end existing rows.
 * - Pairs with an unacknowledged `SetRelationCommand` (`pendingBondPairs`) are never overwritten.
 * - Bonds whose partner is absent from the live roster (`partnerId !in liveHeroIds`) are recorded
 *   or transitioned to `ENDED` with `PARTNER_DIED`, preserving historical marriage counts.
 */
internal object SpecialRelationReconciler {
    fun reconcile(
        campaignKey: String,
        playerHeroId: HeroId,
        gameDay: Int,
        heroes: List<HeroSnapshot>,
        existingRows: List<SpecialRelationEntity>,
        pendingBondPairs: Set<HeroPair> = emptySet(),
        deceasedHeroIds: Set<HeroId>? = null,
        protectedKinshipPairs: Set<HeroPair> = emptySet(),
    ): SpecialRelationSyncDiff {
        if (heroes.isEmpty()) return SpecialRelationSyncDiff()

        val heroById = heroes.associateBy { it.heroId }
        val liveHeroIds = heroById.keys
        fun isPartnerDeceased(partnerId: HeroId): Boolean =
            if (deceasedHeroIds != null) partnerId in deceasedHeroIds else partnerId !in liveHeroIds
        val nonReverted = existingRows.filter { !it.isReverted }
        val allByEdge = nonReverted.groupBy { it.ownerId to it.partnerId }
        val activeByOwner = nonReverted
            .filter { it.status == SpecialRelationStatus.ACTIVE }
            .groupBy { it.ownerId }

        val heroesWithLivingSpouse = hashSetOf<HeroId>()
        for (hero in heroes) {
            if (isPartnerDeceased(hero.heroId)) continue
            val special = hero.nativeSocial?.specialRelations ?: continue
            for ((partnerId, role) in special) {
                if (role == SpecialRelationType.SPOUSE && !isPartnerDeceased(partnerId)) {
                    heroesWithLivingSpouse += hero.heroId
                    heroesWithLivingSpouse += partnerId
                }
            }
        }
        for (row in nonReverted) {
            if (row.status == SpecialRelationStatus.ACTIVE && row.role == SpecialRelationType.SPOUSE) {
                val owner = HeroId(row.ownerId)
                val partner = HeroId(row.partnerId)
                if (!isPartnerDeceased(owner) && !isPartnerDeceased(partner)) {
                    heroesWithLivingSpouse += owner
                    heroesWithLivingSpouse += partner
                }
            }
        }

        // TODO(post-#27): Legacy pre-v1.3 normalization converting unmarried NPC-NPC LOVER rows to BELOVED.
        // Safe to remove once pre-v1.3 saves are retired; keep the rest of SpecialRelationReconciler for live native sync.
        fun normalizeUnmarriedNpcLover(
            ownerId: HeroId,
            partnerId: HeroId,
            role: SpecialRelationType,
        ): SpecialRelationType =
            if (role == SpecialRelationType.LOVER &&
                ownerId != playerHeroId &&
                partnerId != playerHeroId &&
                ownerId !in heroesWithLivingSpouse &&
                partnerId !in heroesWithLivingSpouse
            ) {
                SpecialRelationType.BELOVED
            } else {
                role
            }

        val inserts = mutableListOf<SpecialRelationEntity>()
        val endings = mutableListOf<SpecialRelationEnding>()
        val memories = mutableListOf<MajorEventMemory>()
        val endedIds = hashSetOf<Long>()
        val recordedMemoryPairs = hashSetOf<Pair<HeroPair, String>>()

        fun heroParam(id: HeroId): HeroParam = HeroParam(id, heroById[id]?.name ?: id.value)

        fun recordBondEndedMemory(ownerId: HeroId, partnerId: HeroId, role: SpecialRelationType) {
            val pair = HeroPair.of(ownerId, partnerId)
            if (!recordedMemoryPairs.add(pair to "DIVORCED:${role.name}")) return
            val category = if (role == SpecialRelationType.SWORN_BOND) MemoryCategory.MILESTONE else MemoryCategory.ROMANCE
            val cityId = heroById[pair.heroA]?.cityId ?: heroById[pair.heroB]?.cityId
            memories += MajorEventMemory(
                category = category,
                content = JournalMessages.bondEnded(heroParam(pair.heroA), heroParam(pair.heroB), role),
                cityId = cityId,
                participantIds = pair.toList(),
                primaryReasonCode = MemoryReasonCode.BOND_ENDED,
                reasonDetails = listOfNotNull(
                    journalDetail("ROLE", role.name),
                    journalDetail("REASON", SpecialRelationEndReason.DIVORCED.name),
                    cityId?.let { journalDetail("CITY", it.value) },
                ),
            )
        }

        fun recordSupersededMarriageMemory(ownerId: HeroId, partnerId: HeroId) {
            val pair = HeroPair.of(ownerId, partnerId)
            if (!recordedMemoryPairs.add(pair to "SUPERSEDED:SPOUSE")) return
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
                    journalDetail("REASON", SpecialRelationEndReason.SUPERSEDED.name),
                    cityId?.let { journalDetail("CITY", it.value) },
                ),
            )
        }

        fun endRow(row: SpecialRelationEntity, reason: SpecialRelationEndReason, replacementRole: SpecialRelationType? = null) {
            if (row.id > 0 && endedIds.add(row.id)) {
                endings += SpecialRelationEnding(row.id, reason, gameDay)
                val owner = HeroId(row.ownerId)
                val partner = HeroId(row.partnerId)
                when {
                    reason == SpecialRelationEndReason.DIVORCED ->
                        recordBondEndedMemory(owner, partner, row.role)
                    reason == SpecialRelationEndReason.SUPERSEDED &&
                        replacementRole == SpecialRelationType.SPOUSE &&
                        (row.role == SpecialRelationType.BELOVED || row.role == SpecialRelationType.LOVER) ->
                        recordSupersededMarriageMemory(owner, partner)
                }
            }
        }

        for (owner in heroes) {
            val ownerId = owner.heroId
            val social = owner.nativeSocial ?: continue
            val observedSpecial = social.specialRelations
            val playerStage = if (ownerId != playerHeroId) social.playerRelationship?.stage?.stage else null
            val playerStageRole = playerStage?.toSpecialBondOrNull()

            if (observedSpecial == null) {
                // Incomplete specialRelations map: only observe an explicit player stage bond if present, never end rows.
                if (playerStageRole != null && HeroPair.of(ownerId, playerHeroId) !in pendingBondPairs) {
                    reconcileLivingBond(
                        campaignKey = campaignKey,
                        ownerId = ownerId,
                        partnerId = playerHeroId,
                        role = playerStageRole,
                        gameDay = gameDay,
                        activeOnEdge = allByEdge[ownerId.value to playerHeroId.value]
                            .orEmpty()
                            .filter { it.status == SpecialRelationStatus.ACTIVE },
                        inserts = inserts,
                        endRow = ::endRow,
                    )
                }
                continue
            }

            val observed = linkedMapOf<HeroId, SpecialRelationType>()
            for ((partnerId, role) in observedSpecial) {
                if (partnerId != ownerId) {
                    // An explicit observed role must match the command and its stored completion rows.
                    observed[partnerId] = if (role.toBondTypeOrNull() in social.mutableBonds?.get(partnerId).orEmpty()) {
                        role
                    } else normalizeUnmarriedNpcLover(ownerId, partnerId, role)
                }
            }
            if (ownerId != playerHeroId && playerStageRole != null) {
                // Player progression stage disambiguates BELOVED (GIRLFRIEND) vs LOVER.
                observed[playerHeroId] = playerStageRole
            }

            // 1. Reconcile all observed roles for this owner.
            for ((partnerId, role) in observed) {
                if (!role.isBloodRelative && HeroPair.of(ownerId, partnerId) in pendingBondPairs) continue
                if (role != SpecialRelationType.SPOUSE && !role.isBloodRelative &&
                    HeroPair.of(ownerId, partnerId) in protectedKinshipPairs && !isPartnerDeceased(partnerId)) continue
                val edgeRows = allByEdge[ownerId.value to partnerId.value].orEmpty()
                val activeOnEdge = edgeRows.filter { it.status == SpecialRelationStatus.ACTIVE }

                if (role.isBloodRelative) {
                    if (activeOnEdge.none { it.role == role }) {
                        inserts += SpecialRelationEntity(
                            campaignKey = campaignKey,
                            ownerId = ownerId.value,
                            partnerId = partnerId.value,
                            role = role,
                            status = SpecialRelationStatus.ACTIVE,
                            source = SpecialRelationSource.NATIVE,
                            startedDay = gameDay,
                        )
                    }
                    continue
                }

                if (isPartnerDeceased(partnerId)) {
                    // Partner is confirmed deceased: close active bonds and record historical bond once.
                    for (active in activeOnEdge) {
                        if (!active.role.isBloodRelative) endRow(active, SpecialRelationEndReason.PARTNER_DIED)
                    }
                    if (edgeRows.none { it.role == role }) {
                        inserts += SpecialRelationEntity(
                            campaignKey = campaignKey,
                            ownerId = ownerId.value,
                            partnerId = partnerId.value,
                            role = role,
                            status = SpecialRelationStatus.ENDED,
                            endReason = SpecialRelationEndReason.PARTNER_DIED,
                            source = SpecialRelationSource.NATIVE,
                            startedDay = gameDay,
                            endedDay = gameDay,
                        )
                    }
                } else {
                    reconcileLivingBond(
                        campaignKey = campaignKey,
                        ownerId = ownerId,
                        partnerId = partnerId,
                        role = role,
                        gameDay = gameDay,
                        activeOnEdge = activeOnEdge,
                        inserts = inserts,
                        endRow = ::endRow,
                    )
                }
            }

            // 2. Reconcile ACTIVE mutable bond rows in DB that are absent from the complete native observation.
            for (active in activeByOwner[ownerId.value].orEmpty()) {
                if (active.role.isBloodRelative) continue
                val partnerId = HeroId(active.partnerId)
                if (partnerId in observed) continue
                val pair = HeroPair.of(ownerId, partnerId)
                if (pair in pendingBondPairs) continue

                if (active.role != SpecialRelationType.SPOUSE && pair in protectedKinshipPairs &&
                    !isPartnerDeceased(partnerId)) continue
                if (isPartnerDeceased(partnerId)) {
                    endRow(active, SpecialRelationEndReason.PARTNER_DIED)
                } else if (active.source == SpecialRelationSource.NATIVE ||
                    ownerId == playerHeroId ||
                    partnerId == playerHeroId
                ) {
                    endRow(active, SpecialRelationEndReason.DIVORCED)
                } else if (active.source == SpecialRelationSource.SIMULATION &&
                    active.role == SpecialRelationType.LOVER &&
                    normalizeUnmarriedNpcLover(ownerId, partnerId, active.role) == SpecialRelationType.BELOVED
                ) {
                    endRow(active, SpecialRelationEndReason.SUPERSEDED, SpecialRelationType.BELOVED)
                    inserts += SpecialRelationEntity(
                        campaignKey = campaignKey,
                        ownerId = ownerId.value,
                        partnerId = partnerId.value,
                        role = SpecialRelationType.BELOVED,
                        status = SpecialRelationStatus.ACTIVE,
                        source = SpecialRelationSource.SIMULATION,
                        startedDay = active.startedDay,
                    )
                }
            }
        }

        return SpecialRelationSyncDiff(inserts = inserts, endings = endings, memories = memories)
    }

    /**
     * Returns canonical pairs that previously ended a mutable bond via [SpecialRelationEndReason.DIVORCED]
     * (divorce, breakup, or severed oath) and do not currently hold an active mutable bond.
     */
    fun severedPairs(
        existingRows: List<SpecialRelationEntity>,
        diff: SpecialRelationSyncDiff = SpecialRelationSyncDiff(),
    ): Set<HeroPair> {
        val endedReasonById = diff.endings.associate { it.id to it.endReason }
        val activeMutablePairs = hashSetOf<HeroPair>()
        val divorcedPairs = hashSetOf<HeroPair>()

        for (row in existingRows) {
            if (row.isReverted || row.role.isBloodRelative) continue
            val pair = HeroPair.of(HeroId(row.ownerId), HeroId(row.partnerId))
            val newEndReason = endedReasonById[row.id]
            when {
                newEndReason == SpecialRelationEndReason.DIVORCED -> divorcedPairs += pair
                newEndReason != null -> Unit
                row.status == SpecialRelationStatus.ACTIVE -> activeMutablePairs += pair
                row.status == SpecialRelationStatus.ENDED && row.endReason == SpecialRelationEndReason.DIVORCED ->
                    divorcedPairs += pair
            }
        }
        for (inserted in diff.inserts) {
            if (!inserted.isReverted && !inserted.role.isBloodRelative && inserted.status == SpecialRelationStatus.ACTIVE) {
                activeMutablePairs += HeroPair.of(HeroId(inserted.ownerId), HeroId(inserted.partnerId))
            }
        }
        divorcedPairs.removeAll(activeMutablePairs)
        return divorcedPairs
    }

    /** Builds directed `SIMULATION` bond rows for both directions of [pair], superseding any prior active bond. */
    fun planSimulationBond(
        campaignKey: String,
        pair: HeroPair,
        bond: BondType,
        gameDay: Int,
        existingRows: List<SpecialRelationEntity>,
    ): SpecialRelationSyncDiff {
        val role = bond.toSpecialRelationType()
        val nonRevertedActive = existingRows.filter { !it.isReverted && it.status == SpecialRelationStatus.ACTIVE }
        val inserts = mutableListOf<SpecialRelationEntity>()
        val endings = mutableListOf<SpecialRelationEnding>()

        for ((owner, partner) in listOf(pair.heroA to pair.heroB, pair.heroB to pair.heroA)) {
            val activeOnEdge = nonRevertedActive.filter {
                it.ownerId == owner.value && it.partnerId == partner.value && !it.role.isBloodRelative
            }
            for (row in activeOnEdge) {
                if (row.role != role && row.id > 0) {
                    endings += SpecialRelationEnding(row.id, SpecialRelationEndReason.SUPERSEDED, gameDay)
                }
            }
            if (activeOnEdge.none { it.role == role }) {
                inserts += SpecialRelationEntity(
                    campaignKey = campaignKey,
                    ownerId = owner.value,
                    partnerId = partner.value,
                    role = role,
                    status = SpecialRelationStatus.ACTIVE,
                    source = SpecialRelationSource.SIMULATION,
                    startedDay = gameDay,
                )
            }
        }
        return SpecialRelationSyncDiff(inserts = inserts, endings = endings)
    }

    private fun reconcileLivingBond(
        campaignKey: String,
        ownerId: HeroId,
        partnerId: HeroId,
        role: SpecialRelationType,
        gameDay: Int,
        activeOnEdge: List<SpecialRelationEntity>,
        inserts: MutableList<SpecialRelationEntity>,
        endRow: (SpecialRelationEntity, SpecialRelationEndReason, SpecialRelationType?) -> Unit,
    ) {
        val activeBonds = activeOnEdge.filter { !it.role.isBloodRelative }
        for (active in activeBonds) {
            if (active.role != role) {
                endRow(active, SpecialRelationEndReason.SUPERSEDED, role)
            }
        }
        if (activeBonds.none { it.role == role }) {
            inserts += SpecialRelationEntity(
                campaignKey = campaignKey,
                ownerId = ownerId.value,
                partnerId = partnerId.value,
                role = role,
                status = SpecialRelationStatus.ACTIVE,
                source = SpecialRelationSource.NATIVE,
                startedDay = gameDay,
            )
        }
    }

    private fun RelationStage.toSpecialBondOrNull(): SpecialRelationType? = when {
        this == RelationStage.GIRLFRIEND -> SpecialRelationType.BELOVED
        this == RelationStage.LOVER -> SpecialRelationType.LOVER
        this == RelationStage.COUPLE ||
            this == RelationStage.SOULMATE ||
            this == RelationStage.LOVE_UNTIL_DEATH -> SpecialRelationType.SPOUSE
        path == RelationPath.SWORN_BROTHERHOOD -> SpecialRelationType.SWORN_BOND
        else -> null
    }
}
