package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationPath
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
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
) {
    val isEmpty: Boolean
        get() = inserts.isEmpty() && endings.isEmpty()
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
    ): SpecialRelationSyncDiff {
        if (heroes.isEmpty()) return SpecialRelationSyncDiff()

        val liveHeroIds = heroes.mapTo(hashSetOf()) { it.heroId }
        fun isPartnerDeceased(partnerId: HeroId): Boolean =
            if (deceasedHeroIds != null) partnerId in deceasedHeroIds else partnerId !in liveHeroIds
        val nonReverted = existingRows.filter { !it.isReverted }
        val allByEdge = nonReverted.groupBy { it.ownerId to it.partnerId }
        val activeByOwner = nonReverted
            .filter { it.status == SpecialRelationStatus.ACTIVE }
            .groupBy { it.ownerId }

        val inserts = mutableListOf<SpecialRelationEntity>()
        val endings = mutableListOf<SpecialRelationEnding>()
        val endedIds = hashSetOf<Long>()

        fun endRow(row: SpecialRelationEntity, reason: SpecialRelationEndReason) {
            if (row.id > 0 && endedIds.add(row.id)) {
                endings += SpecialRelationEnding(row.id, reason, gameDay)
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
                if (partnerId != ownerId) observed[partnerId] = role
            }
            if (ownerId != playerHeroId && playerStageRole != null) {
                // Player progression stage disambiguates BELOVED (GIRLFRIEND) vs LOVER.
                observed[playerHeroId] = playerStageRole
            }

            // 1. Reconcile all observed roles for this owner.
            for ((partnerId, role) in observed) {
                if (!role.isBloodRelative && HeroPair.of(ownerId, partnerId) in pendingBondPairs) continue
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
                if (HeroPair.of(ownerId, partnerId) in pendingBondPairs) continue

                if (isPartnerDeceased(partnerId)) {
                    endRow(active, SpecialRelationEndReason.PARTNER_DIED)
                } else if (active.source == SpecialRelationSource.NATIVE ||
                    ownerId == playerHeroId ||
                    partnerId == playerHeroId
                ) {
                    endRow(active, SpecialRelationEndReason.DIVORCED)
                }
            }
        }

        return SpecialRelationSyncDiff(inserts = inserts, endings = endings)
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
        endRow: (SpecialRelationEntity, SpecialRelationEndReason) -> Unit,
    ) {
        val activeBonds = activeOnEdge.filter { !it.role.isBloodRelative }
        for (active in activeBonds) {
            if (active.role != role) {
                endRow(active, SpecialRelationEndReason.SUPERSEDED)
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
