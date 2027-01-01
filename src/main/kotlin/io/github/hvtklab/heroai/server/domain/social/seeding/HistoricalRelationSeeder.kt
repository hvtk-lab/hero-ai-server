package io.github.hvtklab.heroai.server.domain.social.seeding

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.NativeSocialRules
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.defaultStage
import io.github.hvtklab.heroai.server.service.RomanticBondPolicy

class HistoricalRelationSeeder {
    /**
     * Seeds initial canonical mutable bond stances (from `nativeSocial.bonds`), directed native
     * `outgoingLevels` (preserving asymmetry and negative tiers without mirroring), and fallback
     * historical affinity/rivalry scores.
     *
     * Family evidence is never written onto `Relationship` here, eliminating the pre-`#81`
     * roster-order `FATHER` vs. `CHILD` bug (B01).
     */
    fun seed(
        heroes: List<HeroSnapshot>,
        existingRelationships: Map<HeroPair, Relationship>,
        gameDay: Int,
        deceasedHeroIds: Set<HeroId>? = null,
    ): List<Relationship> {
        val heroById = heroes.associateBy { it.heroId }
        fun isConfirmedDeceased(heroId: HeroId): Boolean =
            deceasedHeroIds != null && heroId in deceasedHeroIds
        val working = existingRelationships.toMutableMap()
        val seededPairs = linkedSetOf<HeroPair>()

        // Pass 1: Collect mutable bond claims per canonical pair, then apply in canonical order (C01).
        val bondClaimsByPair = linkedMapOf<HeroPair, MutableSet<BondType>>()
        for (hero in heroes) {
            val bonds = hero.nativeSocial?.bonds ?: continue
            bonds.sworn?.forEach { otherId ->
                if (otherId != hero.heroId) {
                    bondClaimsByPair.getOrPut(HeroPair.of(hero.heroId, otherId)) { linkedSetOf() }.add(BondType.SWORN_BOND)
                }
            }
            bonds.romance?.forEach { (otherId, bond) ->
                if (otherId != hero.heroId) {
                    bondClaimsByPair.getOrPut(HeroPair.of(hero.heroId, otherId)) { linkedSetOf() }.add(bond)
                }
            }
            bonds.spouse?.forEach { otherId ->
                if (otherId != hero.heroId && !isConfirmedDeceased(otherId)) {
                    bondClaimsByPair.getOrPut(HeroPair.of(hero.heroId, otherId)) { linkedSetOf() }.add(BondType.SPOUSE)
                }
            }
        }
        for ((pair, claims) in bondClaimsByPair.entries.sortedWith(compareBy({ it.key.heroA.value }, { it.key.heroB.value }))) {
            val winningBond = RomanticBondPolicy.selectWinningBond(claims) ?: continue
            val current = working[pair] ?: Relationship(pair = pair)
            val updated = applyNativeBond(current, winningBond, gameDay)
            if (updated != current || pair !in working) {
                working[pair] = updated
                seededPairs += pair
            }
        }

        // Pass 2: Directed native outgoingLevels (owner -> partner only; never synthesize reverse).
        for (hero in heroes.sortedBy { it.heroId.value }) {
            hero.nativeSocial?.outgoingLevels?.entries
                ?.sortedBy { it.key.value }
                ?.forEach { (otherId, nativeLevel) ->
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
        for (hero in heroes.sortedBy { it.heroId.value }) {
            for ((otherId, score) in hero.historicalAffinity.entries.sortedBy { it.key.value }) {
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

    private fun applyNativeBond(
        current: Relationship,
        bond: BondType,
        gameDay: Int,
    ): Relationship = when (bond) {
        BondType.SPOUSE -> {
            if (current.bond == BondType.SPOUSE &&
                current.aToB.total >= MILESTONE_MIN_POINTS &&
                current.bToA.total >= MILESTONE_MIN_POINTS
            ) {
                current
            } else {
                current.copy(
                    bond = BondType.SPOUSE,
                    aToB = ensureMinStance(current.aToB, MILESTONE_MIN_POINTS, BondType.SPOUSE),
                    bToA = ensureMinStance(current.bToA, MILESTONE_MIN_POINTS, BondType.SPOUSE),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            }
        }

        BondType.SWORN_BOND -> {
            if (current.bond == BondType.SPOUSE ||
                (current.bond == BondType.SWORN_BOND &&
                    current.aToB.total >= MILESTONE_MIN_POINTS &&
                    current.bToA.total >= MILESTONE_MIN_POINTS)
            ) {
                current
            } else {
                current.copy(
                    bond = BondType.SWORN_BOND,
                    aToB = ensureMinStance(current.aToB, MILESTONE_MIN_POINTS, BondType.SWORN_BOND),
                    bToA = ensureMinStance(current.bToA, MILESTONE_MIN_POINTS, BondType.SWORN_BOND),
                    lastInteractionDay = maxOf(current.lastInteractionDay, gameDay),
                )
            }
        }

        BondType.BELOVED,
        BondType.LOVER,
        -> {
            if (FriendshipStages.isMutableFriendshipStage(current.bond)) {
                current.copy(
                    bond = bond,
                    aToB = ensureMinStance(current.aToB, LOVER_MIN_POINTS, bond),
                    bToA = ensureMinStance(current.bToA, LOVER_MIN_POINTS, bond),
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
            bond = current.bond,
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
        if (current.bond != null) return current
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
                    bond = null,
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
        bond: BondType,
    ): DirectionalStance {
        val deficit = minTotal - stance.total
        val nextMetrics = if (deficit > 0) {
            stance.metrics.copy(favor = stance.metrics.favor + deficit)
        } else {
            stance.metrics
        }
        return DirectionalStance(
            metrics = nextMetrics,
            stage = bond.defaultStage(),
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
