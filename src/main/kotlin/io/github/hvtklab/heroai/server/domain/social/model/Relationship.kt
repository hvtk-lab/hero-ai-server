package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage

/**
 * Directed relationship state for one side (`owner -> target`) of a canonical [HeroPair].
 */
data class DirectionalStance(
    val metrics: RelationMetrics = RelationMetrics(),
    val stage: RelationStage = RelationStage.NONE,
    val capAtBestFriend: Boolean = false,
) {
    val total: Int
        get() = metrics.total

    val level: RelationLevel
        get() = FriendshipStages.levelForPoints(total, stage, capAtBestFriend = capAtBestFriend)

    val isHostile: Boolean
        get() = level.tier < 0

    val isUntouched: Boolean
        get() = metrics == RelationMetrics() && stage == RelationStage.NONE
}

/**
 * Directed relationship state for a canonical unordered [HeroPair] (`heroA < heroB`):
 * - [bond]: optional effective `ACTIVE` mutable social bond hydrated from `social_bonds` (never persisted on `relationships`).
 * - [aToB]: how `pair.heroA` views `pair.heroB` (4 metrics + hysteresis [RelationStage]).
 * - [bToA]: how `pair.heroB` views `pair.heroA` (4 metrics + hysteresis [RelationStage]).
 *
 * Family kinship facts live strictly in `family_evidence_*` and `PreparedFamilyEvidence`.
 */
data class Relationship(
    val pair: HeroPair,
    val bond: BondType? = null,
    val aToB: DirectionalStance = DirectionalStance(),
    val bToA: DirectionalStance = DirectionalStance(),
    val compatibility: CompatibilityScores = CompatibilityScores(),
    val lastInteractionDay: Int = 0,
    val cooldownUntilMonthIndex: Int = 0,
) {
    constructor(
        pair: HeroPair,
        metrics: RelationMetrics,
        bond: BondType? = null,
        stage: RelationStage = bond?.defaultStage() ?: FriendshipStages.stageForPoints(metrics.total),
        compatibility: CompatibilityScores = CompatibilityScores(),
        lastInteractionDay: Int = 0,
        cooldownUntilMonthIndex: Int = 0,
    ) : this(
        pair = pair,
        bond = bond,
        aToB = DirectionalStance(metrics = metrics, stage = stage),
        bToA = DirectionalStance(metrics = metrics, stage = stage),
        compatibility = compatibility,
        lastInteractionDay = lastInteractionDay,
        cooldownUntilMonthIndex = cooldownUntilMonthIndex,
    )

    val metrics: RelationMetrics
        get() = aToB.metrics

    val mutualPoints: Int
        get() = minOf(aToB.total, bToA.total)

    val maxPoints: Int
        get() = maxOf(aToB.total, bToA.total)

    val level: Int
        get() = FriendshipStages.levelForPoints(aToB.total, aToB.stage, bond, aToB.capAtBestFriend).tier

    val isHostile: Boolean
        get() = aToB.isHostile || bToA.isHostile

    val isMutuallyHostile: Boolean
        get() = aToB.isHostile && bToA.isHostile

    val isRomantic: Boolean
        get() = bond?.isRomantic == true

    val isProtectedFromDecay: Boolean
        get() = bond?.isProtectedFromDecay == true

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
            aToB = aToB.copy(metrics = metrics, stage = nextStageA),
            bToA = bToA.copy(metrics = metrics, stage = nextStageB),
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

    fun pointsToLevel(
        points: Int,
        stage: RelationStage? = null,
        bond: BondType? = null,
        capAtBestFriend: Boolean = false,
    ): Int = levelForPoints(points, stage, bond, capAtBestFriend).tier

    fun levelForPoints(
        points: Int,
        stage: RelationStage? = null,
        bond: BondType? = null,
        capAtBestFriend: Boolean = false,
    ): RelationLevel = when {
        stage == RelationStage.BEST_BROTHER ||
            (bond == BondType.SWORN_BOND && points >= LIFEBOUND_BOND_THRESHOLD) ->
            RelationLevel.LIFEBOUND

        stage == RelationStage.GOOD_BROTHER ||
            (bond == BondType.SWORN_BOND && points >= KINDRED_BOND_THRESHOLD) ->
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
    fun restoredFriendshipLevel(points: Int): RelationLevel? =
        levelForPoints(points, capAtBestFriend = true).takeIf { it.tier > 0 }

    fun stageForPoints(points: Int, oppositeSex: Boolean = false): RelationStage = when {
        points >= DEEP_BOND_THRESHOLD ->
            if (oppositeSex) RelationStage.OPPOSITE_SEX_BEST_FRIEND else RelationStage.BEST_FRIEND
        points >= CLOSE_FRIEND_THRESHOLD ->
            if (oppositeSex) RelationStage.OPPOSITE_SEX_GOOD_FRIEND else RelationStage.GOOD_FRIEND
        points >= FRIEND_THRESHOLD ->
            if (oppositeSex) RelationStage.OPPOSITE_SEX_FRIEND else RelationStage.FRIEND
        else -> RelationStage.NONE
    }

    fun isMutableFriendshipStage(bond: BondType?): Boolean = bond == null

    fun updateStage(
        relationship: Relationship,
        heroA: HeroSnapshot? = null,
        heroB: HeroSnapshot? = null,
    ): Relationship {
        val nextA = NativeSocialRules.evaluateStageOnly(relationship.aToB, heroA, heroB, relationship.bond)
        val nextB = NativeSocialRules.evaluateStageOnly(relationship.bToA, heroB, heroA, relationship.bond)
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
        if (updated.bond == previous.bond) return null
        val bond = updated.bond ?: return null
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
