package io.github.hvtklab.heroai.server.domain.social.seeding

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerRelationship
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.defaultStage

private val MANAGED_BOND_ROLES = setOf(
    SpecialRelationType.SPOUSE,
    SpecialRelationType.BELOVED,
    SpecialRelationType.LOVER,
    SpecialRelationType.SWORN_BOND,
)

private val ROMANTIC_ROLES = setOf(
    SpecialRelationType.SPOUSE,
    SpecialRelationType.BELOVED,
    SpecialRelationType.LOVER,
)

/**
 * Reconciles `NPC <-> Player` relationships Native-First from `nativeSocial`, guarded by unacknowledged
 * metric commands ([pendingMetricPairs]) and unacknowledged bond commands ([pendingBondPairs]).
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
        val observedSpecial = npc.nativeSocial?.specialRelations
        val specialWithPlayer = observedSpecial?.get(playerHeroId)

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
                val nativeRole = observedPlayer.deriveSpecialRole(specialWithPlayer)
                val nextRole = if (metricsPending && nativeRole !in MANAGED_BOND_ROLES && existing.specialRole !in MANAGED_BOND_ROLES) {
                    existing.specialRole
                } else {
                    reconcilePlayerSpecialRole(
                        existingRole = existing.specialRole,
                        nativeRole = nativeRole,
                        observedSpecialComplete = observedSpecial != null,
                        specialWithPlayer = specialWithPlayer,
                    )
                }
                val rolePreservedOverNative = nextRole != nativeRole
                val nextStage = when {
                    rolePreservedOverNative -> existing.aToB.stage
                    metricsPending && nextRole == existing.specialRole -> existing.aToB.stage
                    else -> observedPlayer.stage.stage ?: nextRole?.defaultStage() ?: existing.aToB.stage
                }
                val stance = DirectionalStance(metrics = nextMetrics, stage = nextStage)
                existing.copy(specialRole = nextRole, aToB = stance, bToA = stance)
            }

            else -> {
                val withMetrics = existing.withBothStances(metrics = nextMetrics)
                when {
                    specialWithPlayer == SpecialRelationType.SPOUSE ->
                        withMetrics.copy(
                            specialRole = SpecialRelationType.SPOUSE,
                            aToB = withMetrics.aToB.copy(stage = SpecialRelationType.SPOUSE.defaultStage()),
                            bToA = withMetrics.bToA.copy(stage = SpecialRelationType.SPOUSE.defaultStage()),
                        )

                    specialWithPlayer == SpecialRelationType.SWORN_BOND && withMetrics.specialRole !in ROMANTIC_ROLES ->
                        withMetrics.copy(
                            specialRole = SpecialRelationType.SWORN_BOND,
                            aToB = withMetrics.aToB.copy(stage = SpecialRelationType.SWORN_BOND.defaultStage()),
                            bToA = withMetrics.bToA.copy(stage = SpecialRelationType.SWORN_BOND.defaultStage()),
                        )

                    (specialWithPlayer == SpecialRelationType.BELOVED || specialWithPlayer == SpecialRelationType.LOVER) &&
                        FriendshipStages.isMutableFriendshipStage(withMetrics.specialRole) ->
                        withMetrics.copy(
                            specialRole = specialWithPlayer,
                            aToB = withMetrics.aToB.copy(stage = specialWithPlayer.defaultStage()),
                            bToA = withMetrics.bToA.copy(stage = specialWithPlayer.defaultStage()),
                        )

                    specialWithPlayer?.isBloodRelative == true &&
                        FriendshipStages.isMutableFriendshipStage(withMetrics.specialRole) ->
                        withMetrics.copy(
                            specialRole = specialWithPlayer,
                            aToB = withMetrics.aToB.copy(stage = specialWithPlayer.defaultStage()),
                            bToA = withMetrics.bToA.copy(stage = specialWithPlayer.defaultStage()),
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

internal fun NativePlayerRelationship.deriveSpecialRole(
    specialWithPlayer: SpecialRelationType?,
): SpecialRelationType? = when (stage.stage) {
    RelationStage.BROTHER,
    RelationStage.GOOD_BROTHER,
    RelationStage.BEST_BROTHER,
    -> SpecialRelationType.SWORN_BOND

    RelationStage.GIRLFRIEND -> SpecialRelationType.BELOVED
    RelationStage.LOVER -> SpecialRelationType.LOVER

    RelationStage.COUPLE,
    RelationStage.SOULMATE,
    RelationStage.LOVE_UNTIL_DEATH,
    -> SpecialRelationType.SPOUSE

    RelationStage.SAME_BLOOD,
    RelationStage.SAME_BLOOD_BETTER,
    RelationStage.SAME_BLOOD_BEST,
    -> specialWithPlayer?.takeIf { it.isBloodRelative }

    RelationStage.NONE,
    RelationStage.FRIEND,
    RelationStage.OPPOSITE_SEX_FRIEND,
    RelationStage.GOOD_FRIEND,
    RelationStage.OPPOSITE_SEX_GOOD_FRIEND,
    RelationStage.BEST_FRIEND,
    RelationStage.OPPOSITE_SEX_BEST_FRIEND,
    -> null

    null -> specialWithPlayer
}

private fun reconcilePlayerSpecialRole(
    existingRole: SpecialRelationType?,
    nativeRole: SpecialRelationType?,
    observedSpecialComplete: Boolean,
    specialWithPlayer: SpecialRelationType?,
): SpecialRelationType? {
    // Blood kinship is immutable once known: never wipe an existing blood role to null.
    if (existingRole?.isBloodRelative == true && (nativeRole == null || !nativeRole.isBloodRelative)) {
        return existingRole
    }
    // Romance takes priority over stale SWORN unless a complete specialRelations map confirms only SWORN remains.
    if (nativeRole == SpecialRelationType.SWORN_BOND && existingRole in ROMANTIC_ROLES) {
        return if (observedSpecialComplete && specialWithPlayer == SpecialRelationType.SWORN_BOND) {
            SpecialRelationType.SWORN_BOND
        } else {
            existingRole
        }
    }
    // Reconciling a persisted special bond downward requires both playerRelationship and a complete specialRelations map.
    if (existingRole in MANAGED_BOND_ROLES && nativeRole !in MANAGED_BOND_ROLES) {
        return if (observedSpecialComplete && specialWithPlayer == null) {
            nativeRole
        } else {
            existingRole
        }
    }
    return nativeRole
}
