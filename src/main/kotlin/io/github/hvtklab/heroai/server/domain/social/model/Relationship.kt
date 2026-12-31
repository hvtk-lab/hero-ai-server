package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType

/**
 * Directed relationship state for one side (`owner -> target`) of a canonical [HeroPair].
 */
data class DirectionalStance(
    val metrics: RelationMetrics = RelationMetrics(),
    val stage: RelationStage = RelationStage.NONE,
) {
    val total: Int
        get() = metrics.total

    val level: RelationLevel
        get() = FriendshipStages.levelForPoints(total, stage)

    val isHostile: Boolean
        get() = level.tier < 0

    val isUntouched: Boolean
        get() = metrics == RelationMetrics() && stage == RelationStage.NONE
}

/**
 * Three-axis, directed relationship state for a canonical unordered [HeroPair] (`heroA < heroB`):
 * - [specialRole]: active special tie (`SWORN_BOND`, `BELOVED`, `LOVER`, `SPOUSE`, or blood kinship).
 * - [aToB]: how `pair.heroA` views `pair.heroB` (4 metrics + hysteresis [RelationStage]).
 * - [bToA]: how `pair.heroB` views `pair.heroA` (4 metrics + hysteresis [RelationStage]).
 */
data class Relationship(
    val pair: HeroPair,
    val specialRole: SpecialRelationType? = null,
    val aToB: DirectionalStance = DirectionalStance(),
    val bToA: DirectionalStance = DirectionalStance(),
    val compatibility: CompatibilityScores = CompatibilityScores(),
    val lastInteractionDay: Int = 0,
    val cooldownUntilMonthIndex: Int = 0,
) {
    /**
     * Convenience constructor for symmetric initial state (for example player pairs or tests).
     * Requires [metrics] explicitly so `Relationship(pair = ...)` resolves unambiguously to the primary constructor.
     */
    constructor(
        pair: HeroPair,
        metrics: RelationMetrics,
        specialRole: SpecialRelationType? = null,
        stage: RelationStage = specialRole?.defaultStage() ?: FriendshipStages.stageForPoints(metrics.total),
        compatibility: CompatibilityScores = CompatibilityScores(),
        lastInteractionDay: Int = 0,
        cooldownUntilMonthIndex: Int = 0,
    ) : this(
        pair = pair,
        specialRole = specialRole,
        aToB = DirectionalStance(metrics = metrics, stage = stage),
        bToA = DirectionalStance(metrics = metrics, stage = stage),
        compatibility = compatibility,
        lastInteractionDay = lastInteractionDay,
        cooldownUntilMonthIndex = cooldownUntilMonthIndex,
    )

    /** Representative metrics (direction `heroA -> heroB`; equals `bToA` on symmetric/player pairs). */
    val metrics: RelationMetrics
        get() = aToB.metrics

    /** Mutual relationship total (`min` of both directions) used for mutual milestones. */
    val mutualPoints: Int
        get() = minOf(aToB.total, bToA.total)

    /** Highest directional total (useful for sorting / visibility checks). */
    val maxPoints: Int
        get() = maxOf(aToB.total, bToA.total)

    /** Discrete relationship level (`-6..7`) derived from [aToB] and [specialRole]. */
    val level: Int
        get() = FriendshipStages.levelForPoints(aToB.total, aToB.stage, specialRole).tier

    val isHostile: Boolean
        get() = aToB.isHostile || bToA.isHostile

    val isMutuallyHostile: Boolean
        get() = aToB.isHostile && bToA.isHostile

    val isBloodRelative: Boolean
        get() = specialRole?.isBloodRelative == true

    val isRomantic: Boolean
        get() = specialRole?.isRomantic == true

    val isProtectedFromDecay: Boolean
        get() = specialRole == SpecialRelationType.SWORN_BOND ||
            specialRole == SpecialRelationType.SPOUSE ||
            isBloodRelative

    fun stanceOf(ownerId: HeroId): DirectionalStance =
        if (ownerId == pair.heroA) aToB else bToA

    fun withStance(ownerId: HeroId, stance: DirectionalStance): Relationship =
        if (ownerId == pair.heroA) copy(aToB = stance) else copy(bToA = stance)

    fun withBothStances(
        metrics: RelationMetrics,
        stage: RelationStage? = null,
    ): Relationship {
        val nextStageA = stage ?: aToB.stage
        val nextStageB = stage ?: bToA.stage
        return copy(
            aToB = DirectionalStance(metrics = metrics, stage = nextStageA),
            bToA = DirectionalStance(metrics = metrics, stage = nextStageB),
        )
    }
}

internal object FriendshipStages {
    const val BLOOD_FEUD_THRESHOLD = -900
    const val MORTAL_ENEMIES_THRESHOLD = -700
    const val BITTER_ENEMIES_THRESHOLD = -500
    const val ANTAGONISTIC_THRESHOLD = -300
    const val GRUDGE_THRESHOLD = -150
    const val AT_ODDS_THRESHOLD = -50

    const val ACQUAINTANCE_THRESHOLD = 100
    const val FRIEND_THRESHOLD = 300
    const val CLOSE_FRIEND_THRESHOLD = 600
    const val DEEP_BOND_THRESHOLD = 1000
    const val LEGENDARY_BOND_THRESHOLD = 1300
    const val KINDRED_BOND_THRESHOLD = 1600
    const val LIFEBOUND_BOND_THRESHOLD = 2500

    /**
     * Maps total relationship points to discrete relationship level (`-6..7`).
     *
     * Negative tiers mirror the six native levels:
     * `-1` At Odds (`<= -50`), `-2` Grudge (`<= -150`), `-3` Antagonistic (`<= -300`),
     * `-4` Bitter Enemies (`<= -500`), `-5` Mortal Enemies (`<= -700`), `-6` Blood Feud (`<= -900`).
     */
    fun pointsToLevel(
        points: Int,
        stage: RelationStage? = null,
        specialRole: SpecialRelationType? = null,
        capAtBestFriend: Boolean = false,
    ): Int = levelForPoints(points, stage, specialRole, capAtBestFriend).tier

    fun levelForPoints(
        points: Int,
        stage: RelationStage? = null,
        specialRole: SpecialRelationType? = null,
        capAtBestFriend: Boolean = false,
    ): RelationLevel = when {
        stage == RelationStage.BEST_BROTHER ||
            (specialRole == SpecialRelationType.SWORN_BOND && points >= LIFEBOUND_BOND_THRESHOLD) ->
            RelationLevel.LIFEBOUND

        stage == RelationStage.GOOD_BROTHER ||
            (specialRole == SpecialRelationType.SWORN_BOND && points >= KINDRED_BOND_THRESHOLD) ->
            RelationLevel.KINDRED

        points >= LEGENDARY_BOND_THRESHOLD ->
            if (capAtBestFriend) RelationLevel.BEST_FRIEND else RelationLevel.BONDED
        points >= DEEP_BOND_THRESHOLD -> RelationLevel.BEST_FRIEND
        points >= CLOSE_FRIEND_THRESHOLD -> RelationLevel.GOOD_FRIEND
        points >= FRIEND_THRESHOLD -> RelationLevel.FRIEND
        points >= ACQUAINTANCE_THRESHOLD -> RelationLevel.ACQUAINTED
        points > AT_ODDS_THRESHOLD -> RelationLevel.UNACQUAINTED
        points > GRUDGE_THRESHOLD -> RelationLevel.AT_ODDS
        points > ANTAGONISTIC_THRESHOLD -> RelationLevel.GRUDGE
        points > BITTER_ENEMIES_THRESHOLD -> RelationLevel.ANTAGONISTIC
        points > MORTAL_ENEMIES_THRESHOLD -> RelationLevel.BITTER_ENEMIES
        points > BLOOD_FEUD_THRESHOLD -> RelationLevel.MORTAL_ENEMIES
        else -> RelationLevel.BLOOD_FEUD
    }

    /** Restored positive directional friendship tier for repaired/extended kin (caps at `BEST_FRIEND`). */
    fun restoredFriendshipLevel(points: Int): RelationLevel? = when {
        points >= DEEP_BOND_THRESHOLD -> RelationLevel.BEST_FRIEND
        points >= CLOSE_FRIEND_THRESHOLD -> RelationLevel.GOOD_FRIEND
        points >= FRIEND_THRESHOLD -> RelationLevel.FRIEND
        points >= ACQUAINTANCE_THRESHOLD -> RelationLevel.ACQUAINTED
        else -> null
    }

    /** Stateless baseline friendship stage from points alone (used when no prior stage/hero traits are supplied). */
    fun stageForPoints(points: Int, oppositeSex: Boolean = false): RelationStage = when {
        points >= DEEP_BOND_THRESHOLD ->
            if (oppositeSex) RelationStage.OPPOSITE_SEX_BEST_FRIEND else RelationStage.BEST_FRIEND
        points >= CLOSE_FRIEND_THRESHOLD ->
            if (oppositeSex) RelationStage.OPPOSITE_SEX_GOOD_FRIEND else RelationStage.GOOD_FRIEND
        points >= FRIEND_THRESHOLD ->
            if (oppositeSex) RelationStage.OPPOSITE_SEX_FRIEND else RelationStage.FRIEND
        else -> RelationStage.NONE
    }

    fun isMutableFriendshipStage(specialRole: SpecialRelationType?): Boolean = specialRole == null

    fun updateStage(
        relationship: Relationship,
        heroA: HeroSnapshot? = null,
        heroB: HeroSnapshot? = null,
    ): Relationship {
        val nextA = NativeSocialRules.evaluateStageOnly(relationship.aToB, heroA, heroB, relationship.specialRole)
        val nextB = NativeSocialRules.evaluateStageOnly(relationship.bToA, heroB, heroA, relationship.specialRole)
        return if (nextA == relationship.aToB && nextB == relationship.bToA) {
            relationship
        } else {
            relationship.copy(aToB = nextA, bToA = nextB)
        }
    }

    fun transitionCommand(
        previous: Relationship,
        updated: Relationship,
        nextCommandId: () -> CommandId,
    ): SetRelationCommand? {
        if (updated.specialRole == previous.specialRole) return null
        val bond = updated.specialRole?.toBondTypeOrNull() ?: return null
        return SetRelationCommand(
            commandId = nextCommandId(),
            pair = updated.pair,
            relation = bond,
        )
    }
}

data class CompatibilityScores(
    val battle: Int = 0,
    val social: Int = 0,
) {
    val total: Int
        get() = battle + social

    companion object {
        const val MIN_BATTLE = 0
        const val MAX_BATTLE = 18
        const val MIN_SOCIAL = -10
        const val MAX_SOCIAL = 6
    }
}
