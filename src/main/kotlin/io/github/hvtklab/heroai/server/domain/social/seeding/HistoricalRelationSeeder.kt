package io.github.hvtklab.heroai.server.domain.social.seeding

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.NativeSocialRules
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.defaultStage

class HistoricalRelationSeeder {
    /**
     * Seeds initial native bonds (sworn siblings, spouses, blood relatives, lovers), directed
     * native `outgoingLevels` (preserving all 6 negative tiers, positive tiers, and one-way
     * asymmetry without ever synthesizing the reverse direction), and fallback historical
     * affinity/rivalry scores from [heroes] into [existingRelationships].
     *
     * Idempotent: untouched directions are populated once; directions that already hold
     * non-zero metrics or a promoted stage are preserved.
     *
     * Complexity: Time `O(H * (N_rel + N_lvl + H_aff))`, Space `O(H + P_seeded)` where `H = heroes.size`.
     */
    fun seed(
        heroes: List<HeroSnapshot>,
        existingRelationships: Map<HeroPair, Relationship>,
        gameDay: Int,
        deceasedHeroIds: Set<HeroId>? = null,
    ): List<Relationship> {
        val heroById = heroes.associateBy { it.heroId }
        fun isDeceased(heroId: HeroId): Boolean =
            if (deceasedHeroIds != null) heroId in deceasedHeroIds else heroId !in heroById
        val working = existingRelationships.toMutableMap()
        val seededPairs = linkedSetOf<HeroPair>()

        // Pass 1: Special relations (sworn, spouse, beloved, lover, blood kinship).
        for (hero in heroes) {
            hero.nativeSocial?.specialRelations?.forEach { (otherId, specialRole) ->
                if (otherId == hero.heroId) return@forEach
                // Deceased historical spouses are tracked as ENDED/PARTNER_DIED in special_relations, not live SPOUSE rows.
                if (specialRole == SpecialRelationType.SPOUSE && isDeceased(otherId)) return@forEach
                val pair = HeroPair.of(hero.heroId, otherId)
                val current = working[pair] ?: Relationship(pair = pair)
                val updated = applyNativeSpecialRelation(current, specialRole, gameDay)
                if (updated != current || pair !in working) {
                    working[pair] = updated
                    seededPairs += pair
                }
            }
        }

        // Pass 2: Directed native outgoingLevels (owner -> partner only; never synthesize reverse).
        for (hero in heroes) {
            hero.nativeSocial?.outgoingLevels?.forEach { (otherId, nativeLevel) ->
                if (otherId == hero.heroId) return@forEach
                val level = nativeLevel.level ?: return@forEach
                if (level == RelationLevel.UNACQUAINTED) return@forEach
                val pair = HeroPair.of(hero.heroId, otherId)
                val current = working[pair] ?: Relationship(pair = pair)
                val updated = applyDirectedOutgoingLevel(
                    current = current,
                    owner = hero,
                    target = heroById[otherId],
                    level = level,
                    gameDay = gameDay,
                )
                if (updated != current || pair !in working) {
                    working[pair] = updated
                    seededPairs += pair
                }
            }
        }

        // Pass 3: Historical affinity / rivalry fallback for directions still untouched.
        for (hero in heroes) {
            for ((otherId, score) in hero.historicalAffinity) {
                if (otherId == hero.heroId) continue
                val pair = HeroPair.of(hero.heroId, otherId)
                val current = working[pair] ?: Relationship(pair = pair)
                val updated = applyHistoricalAffinity(
                    current = current,
                    owner = hero,
                    target = heroById[otherId],
                    score = score,
                    gameDay = gameDay,
                )
                if (updated != current) {
                    working[pair] = updated
                    seededPairs += pair
                }
            }
        }

        return seededPairs.mapNotNull { working[it] }
    }

    private fun applyNativeSpecialRelation(
        current: Relationship,
        role: SpecialRelationType,
        gameDay: Int,
    ): Relationship = when (role) {
        SpecialRelationType.SPOUSE -> {
            if (current.specialRole == SpecialRelationType.SPOUSE &&
                current.aToB.total >= MILESTONE_MIN_POINTS &&
                current.bToA.total >= MILESTONE_MIN_POINTS
            ) {
                current
            } else {
                current.copy(
                    specialRole = SpecialRelationType.SPOUSE,
                    aToB = ensureMinStance(current.aToB, MILESTONE_MIN_POINTS, SpecialRelationType.SPOUSE),
                    bToA = ensureMinStance(current.bToA, MILESTONE_MIN_POINTS, SpecialRelationType.SPOUSE),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            }
        }

        SpecialRelationType.SWORN_BOND -> {
            if (current.specialRole == SpecialRelationType.SPOUSE ||
                (current.specialRole == SpecialRelationType.SWORN_BOND &&
                    current.aToB.total >= MILESTONE_MIN_POINTS &&
                    current.bToA.total >= MILESTONE_MIN_POINTS)
            ) {
                current
            } else {
                current.copy(
                    specialRole = SpecialRelationType.SWORN_BOND,
                    aToB = ensureMinStance(current.aToB, MILESTONE_MIN_POINTS, SpecialRelationType.SWORN_BOND),
                    bToA = ensureMinStance(current.bToA, MILESTONE_MIN_POINTS, SpecialRelationType.SWORN_BOND),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            }
        }

        SpecialRelationType.FATHER,
        SpecialRelationType.MOTHER,
        SpecialRelationType.CHILD,
        SpecialRelationType.BROTHER,
        SpecialRelationType.SISTER,
        -> {
            if (FriendshipStages.isMutableFriendshipStage(current.specialRole)) {
                current.copy(
                    specialRole = role,
                    aToB = current.aToB.copy(stage = role.defaultStage()),
                    bToA = current.bToA.copy(stage = role.defaultStage()),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            } else {
                current
            }
        }

        SpecialRelationType.BELOVED,
        SpecialRelationType.LOVER,
        -> {
            if (FriendshipStages.isMutableFriendshipStage(current.specialRole)) {
                current.copy(
                    specialRole = role,
                    aToB = ensureMinStance(current.aToB, LOVER_MIN_POINTS, role),
                    bToA = ensureMinStance(current.bToA, LOVER_MIN_POINTS, role),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            } else {
                current
            }
        }
    }

    private fun applyDirectedOutgoingLevel(
        current: Relationship,
        owner: HeroSnapshot,
        target: HeroSnapshot?,
        level: RelationLevel,
        gameDay: Int,
    ): Relationship {
        val currentOwnerStance = current.stanceOf(owner.heroId)
        if (!currentOwnerStance.isUntouched) {
            return current
        }

        val seededStance = NativeSocialRules.seedStanceFromLevel(
            level = level,
            owner = owner,
            target = target,
            specialRole = current.specialRole,
        )
        val otherId = if (owner.heroId == current.pair.heroA) current.pair.heroB else current.pair.heroA
        val otherStance = current.stanceOf(otherId)

        val nextSocialCompat = when {
            level.tier < 0 -> {
                val floor = NativeSocialRules.negativeSocialCompatFloor(level) ?: RIVAL_SOCIAL_COMPAT
                val adjustedFloor = if (otherStance.level.tier >= RelationLevel.FRIEND.tier) {
                    maxOf(floor, ASYMMETRIC_HOSTILE_SOCIAL_COMPAT)
                } else {
                    floor
                }
                minOf(current.compatibility.social, adjustedFloor)
            }

            level.tier >= RelationLevel.FRIEND.tier && !otherStance.isHostile ->
                maxOf(current.compatibility.social, FRIEND_SOCIAL_COMPAT)

            else -> current.compatibility.social
        }

        return current
            .withStance(owner.heroId, seededStance)
            .copy(
                compatibility = current.compatibility.copy(social = nextSocialCompat),
                lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
            )
    }

    private fun applyHistoricalAffinity(
        current: Relationship,
        owner: HeroSnapshot,
        target: HeroSnapshot?,
        score: Int,
        gameDay: Int,
    ): Relationship {
        if (current.specialRole != null) return current
        val ownerStance = current.stanceOf(owner.heroId)
        if (!ownerStance.isUntouched) return current

        return when {
            score >= FRIEND_SCORE_THRESHOLD -> {
                if (current.isHostile) return current
                val basePoints = if (score >= SOULMATE_SCORE_THRESHOLD) SOULMATE_BASE_POINTS else FRIEND_BASE_POINTS
                val oppositeSex = NativeSocialRules.isOppositeSex(owner, target)
                val seededStance = DirectionalStance(
                    metrics = RelationMetrics(favor = basePoints),
                    stage = FriendshipStages.stageForPoints(basePoints, oppositeSex),
                )
                current
                    .withStance(owner.heroId, seededStance)
                    .copy(
                        compatibility = current.compatibility.copy(
                            social = maxOf(current.compatibility.social, FRIEND_SOCIAL_COMPAT),
                        ),
                        lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                    )
            }

            score in RIVAL_SCORE_MIN..RIVAL_SCORE_MAX -> {
                val seededStance = NativeSocialRules.seedStanceFromLevel(
                    level = RelationLevel.ANTAGONISTIC,
                    owner = owner,
                    target = target,
                    specialRole = null,
                )
                current
                    .withStance(owner.heroId, seededStance)
                    .copy(
                        compatibility = current.compatibility.copy(
                            social = minOf(current.compatibility.social, RIVAL_SOCIAL_COMPAT),
                        ),
                        lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                    )
            }

            else -> current
        }
    }

    private fun ensureMinStance(
        stance: DirectionalStance,
        minTotal: Int,
        role: SpecialRelationType,
    ): DirectionalStance {
        val deficit = minTotal - stance.total
        val nextMetrics = if (deficit > 0) {
            stance.metrics.copy(favor = stance.metrics.favor + deficit)
        } else {
            stance.metrics
        }
        return DirectionalStance(
            metrics = nextMetrics,
            stage = role.defaultStage(),
        )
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
        const val ASYMMETRIC_HOSTILE_SOCIAL_COMPAT = -2
    }
}
