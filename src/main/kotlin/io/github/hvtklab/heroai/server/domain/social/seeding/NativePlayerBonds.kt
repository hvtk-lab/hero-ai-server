package io.github.hvtklab.heroai.server.domain.social.seeding

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.RelationType
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.deriveServerRelationType
import io.github.hvtklab.heroai.server.domain.social.model.toServerRelationType

private val SPECIAL_BOND_TYPES = setOf(
    RelationType.SPOUSE,
    RelationType.BELOVED,
    RelationType.LOVER,
    RelationType.SWORN_BOND,
)

private val ROMANTIC_BOND_TYPES = setOf(
    RelationType.SPOUSE,
    RelationType.BELOVED,
    RelationType.LOVER,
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

        val withMetrics = existing.copy(metrics = nextMetrics)
        val updated = when {
            bondPending -> withMetrics

            observedPlayer != null -> {
                val nativeType = observedPlayer.deriveServerRelationType(specialWithPlayer)
                if (metricsPending && nativeType !in SPECIAL_BOND_TYPES && withMetrics.type !in SPECIAL_BOND_TYPES) {
                    withMetrics
                } else {
                    val nextType = reconcilePlayerType(
                        existingType = withMetrics.type,
                        nativeType = nativeType,
                        observedSpecialComplete = observedSpecial != null,
                        specialWithPlayer = specialWithPlayer,
                    )
                    withMetrics.copy(type = nextType)
                }
            }

            else -> {
                val fallbackRole = specialWithPlayer?.toServerRelationType() ?: RelationType.STRANGER
                when {
                    fallbackRole == RelationType.SPOUSE -> withMetrics.copy(type = RelationType.SPOUSE)
                    fallbackRole == RelationType.SWORN_BOND && withMetrics.type !in ROMANTIC_BOND_TYPES ->
                        withMetrics.copy(type = RelationType.SWORN_BOND)
                    (fallbackRole == RelationType.BELOVED || fallbackRole == RelationType.LOVER) &&
                        FriendshipStages.isMutableFriendshipStage(withMetrics.type) ->
                        withMetrics.copy(type = fallbackRole)
                    metricsPending -> withMetrics
                    else -> FriendshipStages.updateStage(withMetrics)
                }
            }
        }

        if (updated != existing) add(updated)
    }
}

private fun reconcilePlayerType(
    existingType: RelationType,
    nativeType: RelationType,
    observedSpecialComplete: Boolean,
    specialWithPlayer: SpecialRelationType?,
): RelationType {
    // Romance takes priority over stale SWORN unless a complete specialRelations map confirms only SWORN remains.
    if (nativeType == RelationType.SWORN_BOND && existingType in ROMANTIC_BOND_TYPES) {
        return if (observedSpecialComplete && specialWithPlayer == SpecialRelationType.SWORN_BOND) {
            RelationType.SWORN_BOND
        } else {
            existingType
        }
    }
    // Reconciling a persisted special bond downward requires both playerRelationship and a complete specialRelations map.
    if (existingType in SPECIAL_BOND_TYPES && nativeType !in SPECIAL_BOND_TYPES) {
        return if (observedSpecialComplete && specialWithPlayer == null) {
            nativeType
        } else {
            existingType
        }
    }
    return nativeType
}
