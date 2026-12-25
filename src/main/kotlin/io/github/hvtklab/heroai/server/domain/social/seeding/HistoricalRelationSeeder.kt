package io.github.hvtklab.heroai.server.domain.social.seeding

import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.server.domain.social.model.RelationType
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.toServerRelationType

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
        val liveHeroIds = heroes.mapTo(hashSetOf()) { it.heroId }

        for (hero in heroes) {
            hero.nativeSocial?.specialRelations?.forEach { (otherId, specialRole) ->
                if (otherId == hero.heroId) return@forEach
                // Deceased historical partners (absent from live roster) are recorded as ENDED/PARTNER_DIED
                // in special_relations rather than seeded as active bonds in relationships.
                if (!specialRole.isBloodRelative && otherId !in liveHeroIds) return@forEach
                val pair = HeroPair.of(hero.heroId, otherId)
                val current = working[pair] ?: Relationship(pair = pair)
                val updated = applyNativeRelation(current, specialRole.toServerRelationType(), gameDay)
                if (updated != current || pair !in working) {
                    working[pair] = updated
                    seededPairs += pair
                }
            }
            hero.nativeSocial?.outgoingLevels?.forEach { (otherId, nativeLevel) ->
                if (otherId == hero.heroId) return@forEach
                val tier = nativeLevel.level?.tier ?: return@forEach
                if (tier > -2) return@forEach
                val pair = HeroPair.of(hero.heroId, otherId)
                val current = working[pair] ?: Relationship(pair = pair)
                val updated = applyNativeRelation(current, RelationType.HOSTILE, gameDay)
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
        relationType: RelationType,
        gameDay: Int,
    ): Relationship = when (relationType) {
        RelationType.SPOUSE -> {
            if (current.type == RelationType.SPOUSE && current.metrics.total >= MILESTONE_MIN_POINTS) {
                current
            } else {
                current.copy(
                    type = RelationType.SPOUSE,
                    metrics = ensureMinTotalPoints(current, MILESTONE_MIN_POINTS),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            }
        }

        RelationType.SWORN_BOND -> {
            if (current.type == RelationType.SPOUSE ||
                (current.type == RelationType.SWORN_BOND && current.metrics.total >= MILESTONE_MIN_POINTS)
            ) {
                current
            } else {
                current.copy(
                    type = RelationType.SWORN_BOND,
                    metrics = ensureMinTotalPoints(current, MILESTONE_MIN_POINTS),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            }
        }

        RelationType.FATHER,
        RelationType.MOTHER,
        RelationType.CHILDREN,
        RelationType.BROTHER,
        RelationType.SISTER,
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

        RelationType.BELOVED,
        RelationType.LOVER,
        -> {
            if (FriendshipStages.isMutableFriendshipStage(current.type)) {
                current.copy(
                    type = relationType,
                    metrics = ensureMinTotalPoints(current, LOVER_MIN_POINTS),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            } else {
                current
            }
        }

        RelationType.HOSTILE -> {
            if (current.type == RelationType.STRANGER) {
                current.copy(
                    type = RelationType.HOSTILE,
                    compatibility = current.compatibility.copy(
                        social = minOf(current.compatibility.social, RIVAL_SOCIAL_COMPAT),
                    ),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            } else {
                current
            }
        }

        RelationType.STRANGER,
        RelationType.ACQUAINTED,
        RelationType.FRIEND,
        -> current
    }

    private fun applyHistoricalAffinity(
        current: Relationship,
        score: Int,
        gameDay: Int,
    ): Relationship {
        if (current.type == RelationType.SWORN_BOND ||
            current.type == RelationType.SPOUSE ||
            current.type == RelationType.FATHER ||
            current.type == RelationType.MOTHER ||
            current.type == RelationType.CHILDREN ||
            current.type == RelationType.BROTHER ||
            current.type == RelationType.SISTER ||
            current.type == RelationType.HOSTILE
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
                    type = if (current.type == RelationType.STRANGER) RelationType.HOSTILE else current.type,
                    compatibility = current.compatibility.copy(
                        social = minOf(current.compatibility.social, RIVAL_SOCIAL_COMPAT),
                    ),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            }

            else -> current
        }
    }

    private fun ensureMinTotalPoints(current: Relationship, minTotal: Int): io.github.hvtklab.heroai.contract.social.model.RelationMetrics {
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
