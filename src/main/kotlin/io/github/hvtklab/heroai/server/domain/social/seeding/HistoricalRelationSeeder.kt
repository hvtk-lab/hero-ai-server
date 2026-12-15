package io.github.hvtklab.heroai.server.domain.social.seeding

import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.Relationship

class HistoricalRelationSeeder {
    /**
     * Seeds initial native bonds (sworn siblings, spouses, blood relatives, lovers) and historical
     * affinity/rivalry scores from [heroes] into [existingRelationships].
     *
     * Complexity: Time `O(H * (N_rel + H_aff))`, Space `O(H + P_seeded)` where `H = heroes.size`.
     */
    fun seed(
        heroes: List<HeroSnapshot>,
        existingRelationships: Map<HeroPair, Relationship>,
        gameDay: Int,
    ): List<Relationship> {
        val working = existingRelationships.toMutableMap()
        val seededPairs = linkedSetOf<HeroPair>()

        for (hero in heroes) {
            for ((otherId, relationType) in hero.nativeRelations) {
                if (otherId == hero.heroId) continue
                val pair = HeroPair.of(hero.heroId, otherId)
                val current = working[pair] ?: Relationship(pair = pair)
                val updated = applyNativeRelation(current, relationType, gameDay)
                if (updated != current || pair !in working) {
                    working[pair] = updated
                    seededPairs += pair
                }
            }

            for ((otherId, score) in hero.historicalAffinity) {
                if (otherId == hero.heroId) continue
                val pair = HeroPair.of(hero.heroId, otherId)
                val current = working[pair] ?: Relationship(pair = pair)
                val updated = applyHistoricalAffinity(current, score, gameDay)
                if (updated != current) {
                    working[pair] = updated
                    seededPairs += pair
                }
            }
        }

        return seededPairs.mapNotNull { working[it] }
    }

    private fun applyNativeRelation(
        current: Relationship,
        relationType: HeroRelationType,
        gameDay: Int,
    ): Relationship = when (relationType) {
        HeroRelationType.SPOUSE -> {
            if (current.type == HeroRelationType.SPOUSE && current.metrics.total >= MILESTONE_MIN_POINTS) {
                current
            } else {
                current.copy(
                    type = HeroRelationType.SPOUSE,
                    metrics = ensureMinTotalPoints(current, MILESTONE_MIN_POINTS),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            }
        }

        HeroRelationType.SWORN_SIBLING -> {
            if (current.type == HeroRelationType.SPOUSE ||
                (current.type == HeroRelationType.SWORN_SIBLING && current.metrics.total >= MILESTONE_MIN_POINTS)
            ) {
                current
            } else {
                current.copy(
                    type = HeroRelationType.SWORN_SIBLING,
                    metrics = ensureMinTotalPoints(current, MILESTONE_MIN_POINTS),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            }
        }

        HeroRelationType.PARENT,
        HeroRelationType.CHILD,
        HeroRelationType.SIBLING,
        -> {
            if (FriendshipStages.isMutableFriendshipStage(current.type)) {
                current.copy(
                    type = relationType,
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            } else {
                current
            }
        }

        HeroRelationType.LOVER -> {
            if (FriendshipStages.isMutableFriendshipStage(current.type)) {
                current.copy(
                    type = HeroRelationType.LOVER,
                    metrics = ensureMinTotalPoints(current, LOVER_MIN_POINTS),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            } else {
                current
            }
        }

        HeroRelationType.RIVAL -> {
            if (current.type == HeroRelationType.STRANGER) {
                current.copy(
                    type = HeroRelationType.RIVAL,
                    compatibility = current.compatibility.copy(
                        social = minOf(current.compatibility.social, RIVAL_SOCIAL_COMPAT),
                    ),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            } else {
                current
            }
        }

        HeroRelationType.HOSTILE -> {
            if (FriendshipStages.isMutableFriendshipStage(current.type) || current.type == HeroRelationType.RIVAL) {
                current.copy(
                    type = HeroRelationType.HOSTILE,
                    compatibility = current.compatibility.copy(
                        social = minOf(current.compatibility.social, RIVAL_SOCIAL_COMPAT),
                    ),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            } else {
                current
            }
        }

        HeroRelationType.STRANGER,
        HeroRelationType.ACQUAINTANCE,
        HeroRelationType.FRIEND,
        HeroRelationType.CLOSE_FRIEND,
        -> current
    }

    private fun applyHistoricalAffinity(
        current: Relationship,
        score: Int,
        gameDay: Int,
    ): Relationship {
        if (current.type == HeroRelationType.SWORN_SIBLING ||
            current.type == HeroRelationType.SPOUSE ||
            current.type == HeroRelationType.PARENT ||
            current.type == HeroRelationType.CHILD ||
            current.type == HeroRelationType.SIBLING ||
            current.type == HeroRelationType.HOSTILE
        ) {
            return current
        }

        return when {
            score >= FRIEND_SCORE_THRESHOLD -> {
                val basePoints = if (score >= SOULMATE_SCORE_THRESHOLD) SOULMATE_BASE_POINTS else FRIEND_BASE_POINTS
                val withMetrics = current.copy(
                    metrics = ensureMinTotalPoints(current, basePoints),
                    compatibility = current.compatibility.copy(
                        social = maxOf(current.compatibility.social, FRIEND_SOCIAL_COMPAT),
                    ),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
                FriendshipStages.updateStage(withMetrics)
            }

            score in RIVAL_SCORE_MIN..RIVAL_SCORE_MAX -> {
                current.copy(
                    type = if (current.type == HeroRelationType.STRANGER) HeroRelationType.RIVAL else current.type,
                    compatibility = current.compatibility.copy(
                        social = minOf(current.compatibility.social, RIVAL_SOCIAL_COMPAT),
                    ),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            }

            else -> current
        }
    }

    private fun ensureMinTotalPoints(current: Relationship, minTotal: Int): io.github.hvtklab.heroai.contract.common.RelationMetrics {
        val deficit = minTotal - current.metrics.total
        return if (deficit > 0) {
            current.metrics.copy(favor = current.metrics.favor + deficit)
        } else {
            current.metrics
        }
    }

    companion object {
        const val MILESTONE_MIN_POINTS = 1100
        const val LOVER_MIN_POINTS = 600
        const val SOULMATE_SCORE_THRESHOLD = 8
        const val FRIEND_SCORE_THRESHOLD = 6
        const val SOULMATE_BASE_POINTS = 550
        const val FRIEND_BASE_POINTS = 350
        const val FRIEND_SOCIAL_COMPAT = 2
        const val RIVAL_SCORE_MIN = 1
        const val RIVAL_SCORE_MAX = 3
        const val RIVAL_SOCIAL_COMPAT = -6
    }
}
