package io.github.hvtklab.heroai.server.domain.social.seeding

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerRelationship
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.RomanceObservation
import io.github.hvtklab.heroai.server.domain.social.model.defaultStage
import io.github.hvtklab.heroai.server.domain.social.model.isRomantic
import io.github.hvtklab.heroai.server.domain.social.model.observeRomanceToward
import io.github.hvtklab.heroai.server.service.RomanticBondPolicy

/**
 * Reconciles `NPC <-> Player` relationships Native-First from `nativeSocial`, guarded by unacknowledged
 * metric commands ([pendingMetricPairs]) and unacknowledged bond commands ([pendingBondPairs]).
 *
 * Progression stage `SAME_BLOOD` never creates synthetic family edges or mutable bonds (`#81`, B09).
 */
internal fun nativePlayerBonds(
    heroes: List<HeroSnapshot>,
    playerHeroId: HeroId,
    working: Map<HeroPair, Relationship>,
    pendingMetricPairs: Set<HeroPair> = emptySet(),
    pendingBondPairs: Set<HeroPair> = emptySet(),
): List<Relationship> = buildList {
    val playerHero = heroes.firstOrNull { it.heroId == playerHeroId }
    for (npc in heroes) {
        if (npc.heroId == playerHeroId) continue
        val pair = HeroPair.of(playerHeroId, npc.heroId)
        val existing = working[pair] ?: Relationship(pair = pair)
        val observedPlayer = npc.nativeSocial?.playerRelationship
        val observedBonds = npc.nativeSocial?.bonds
        val bondClaimsWithPlayer = observedBonds?.claimsToward(playerHeroId).orEmpty()
        val bondWithPlayer = RomanticBondPolicy.selectWinningBond(bondClaimsWithPlayer)
        val romanceWithPlayer = observedBonds.observeRomanceToward(playerHeroId)
        val hasUnclassifiedRomanceWithPlayer = romanceWithPlayer is RomanceObservation.Unclassified
        val observedBondsComplete = observedBonds != null &&
            observedBonds.sworn != null &&
            observedBonds.romance != null &&
            observedBonds.spouse != null

        val metricsPending = pair in pendingMetricPairs
        val bondPending = pair in pendingBondPairs
        if (metricsPending && bondPending) continue

        val nextMetrics = if (metricsPending) {
            existing.metrics
        } else {
            observedPlayer?.metrics?.let {
                RelationMetrics(it.favor, it.respect, it.gratitude, it.approval)
            } ?: npc.nativePlayerMetrics
        }

        val updated = when {
            bondPending -> existing.withBothStances(metrics = nextMetrics)

            observedPlayer != null -> {
                val nativeBond = observedPlayer.deriveBond(bondWithPlayer)
                val nextBond = if (metricsPending && nativeBond == null && existing.bond == null) {
                    null
                } else {
                    reconcilePlayerBond(
                        existingBond = existing.bond,
                        nativeBond = nativeBond,
                        observedBondsComplete = observedBondsComplete,
                        bondWithPlayer = bondWithPlayer,
                        hasUnclassifiedRomanceWithPlayer = hasUnclassifiedRomanceWithPlayer,
                    )
                }
                val bondPreservedOverNative = nextBond != nativeBond
                val nextStage = when {
                    bondPreservedOverNative -> existing.aToB.stage
                    metricsPending && nextBond == existing.bond -> existing.aToB.stage
                    else -> observedPlayer.stage.stage ?: nextBond?.defaultStage() ?: existing.aToB.stage
                }
                val stance = DirectionalStance(metrics = nextMetrics, stage = nextStage)
                existing.copy(bond = nextBond, aToB = stance, bToA = stance)
            }

            else -> {
                val withMetrics = existing.withBothStances(metrics = nextMetrics)
                when {
                    bondWithPlayer == BondType.SPOUSE ->
                        withMetrics.copy(
                            bond = BondType.SPOUSE,
                            aToB = withMetrics.aToB.copy(stage = BondType.SPOUSE.defaultStage()),
                            bToA = withMetrics.bToA.copy(stage = BondType.SPOUSE.defaultStage()),
                        )

                    bondWithPlayer == BondType.SWORN_BOND && withMetrics.bond?.isRomantic != true && !hasUnclassifiedRomanceWithPlayer ->
                        withMetrics.copy(
                            bond = BondType.SWORN_BOND,
                            aToB = withMetrics.aToB.copy(stage = BondType.SWORN_BOND.defaultStage()),
                            bToA = withMetrics.bToA.copy(stage = BondType.SWORN_BOND.defaultStage()),
                        )

                    (bondWithPlayer == BondType.BELOVED || bondWithPlayer == BondType.LOVER) &&
                        FriendshipStages.isMutableFriendshipStage(withMetrics.bond) ->
                        withMetrics.copy(
                            bond = bondWithPlayer,
                            aToB = withMetrics.aToB.copy(stage = bondWithPlayer.defaultStage()),
                            bToA = withMetrics.bToA.copy(stage = bondWithPlayer.defaultStage()),
                        )

                    metricsPending -> withMetrics
                    else -> {
                        val heroA = if (pair.heroA == npc.heroId) npc else playerHero
                        val heroB = if (pair.heroB == npc.heroId) npc else playerHero
                        FriendshipStages.updateStage(withMetrics, heroA, heroB)
                    }
                }
            }
        }

        if (updated != existing) add(updated)
    }
}

internal fun NativeBondSnapshot.claimsToward(partnerId: HeroId): Set<BondType> = buildSet {
    if (sworn?.contains(partnerId) == true) add(BondType.SWORN_BOND)
    romance?.get(partnerId)?.let(::add)
    if (spouse?.contains(partnerId) == true) add(BondType.SPOUSE)
}

internal fun NativePlayerRelationship.deriveBond(
    bondWithPlayer: BondType?,
): BondType? = when (stage.stage) {
    RelationStage.BROTHER,
    RelationStage.GOOD_BROTHER,
    RelationStage.BEST_BROTHER,
    -> BondType.SWORN_BOND

    RelationStage.GIRLFRIEND -> BondType.BELOVED
    RelationStage.LOVER -> BondType.LOVER

    RelationStage.COUPLE,
    RelationStage.SOULMATE,
    RelationStage.LOVE_UNTIL_DEATH,
    -> BondType.SPOUSE

    RelationStage.SAME_BLOOD,
    RelationStage.SAME_BLOOD_BETTER,
    RelationStage.SAME_BLOOD_BEST,
    -> bondWithPlayer

    RelationStage.NONE,
    RelationStage.FRIEND,
    RelationStage.OPPOSITE_SEX_FRIEND,
    RelationStage.GOOD_FRIEND,
    RelationStage.OPPOSITE_SEX_GOOD_FRIEND,
    RelationStage.BEST_FRIEND,
    RelationStage.OPPOSITE_SEX_BEST_FRIEND,
    -> null

    null -> bondWithPlayer
}

private fun reconcilePlayerBond(
    existingBond: BondType?,
    nativeBond: BondType?,
    observedBondsComplete: Boolean,
    bondWithPlayer: BondType?,
    hasUnclassifiedRomanceWithPlayer: Boolean = false,
): BondType? {
    // D22 / R1: Unclassified romance preserves an existing romantic bond against SWORN or empty stage.
    if (hasUnclassifiedRomanceWithPlayer && existingBond?.isRomantic == true &&
        (nativeBond == null || nativeBond == BondType.SWORN_BOND)
    ) {
        return existingBond
    }
    // Romance takes priority over stale SWORN unless complete bond slots confirm only SWORN remains.
    if (nativeBond == BondType.SWORN_BOND && existingBond?.isRomantic == true) {
        return if (observedBondsComplete && bondWithPlayer == BondType.SWORN_BOND && !hasUnclassifiedRomanceWithPlayer) {
            BondType.SWORN_BOND
        } else {
            existingBond
        }
    }
    // Reconciling a persisted bond downward requires both playerRelationship and complete bond slots.
    if (existingBond != null && nativeBond == null) {
        return if (observedBondsComplete && bondWithPlayer == null && !hasUnclassifiedRomanceWithPlayer) null else existingBond
    }
    return nativeBond
}
