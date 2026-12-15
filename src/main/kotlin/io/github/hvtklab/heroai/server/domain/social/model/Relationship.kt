package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.bridge.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.CommandId

data class Relationship(
    val pair: HeroPair,
    val type: HeroRelationType = HeroRelationType.STRANGER,
    val metrics: RelationMetrics = RelationMetrics(),
    val compatibility: CompatibilityScores = CompatibilityScores(),
    val lastInteractionDay: Int = 0,
    val cooldownUntilMonthIndex: Int = 0,
) {
    /** Discrete relationship level (`-3..5`) derived from [metrics.total]. */
    val level: Int
        get() = FriendshipStages.pointsToLevel(metrics.total)
}

internal object FriendshipStages {
    const val ANTAGONISTIC_THRESHOLD = -300
    const val GRUDGE_THRESHOLD = -150
    const val AT_ODDS_MAX_POINTS = -1
    const val ACQUAINTANCE_THRESHOLD = 100
    const val FRIEND_THRESHOLD = 300
    const val CLOSE_FRIEND_THRESHOLD = 600
    const val DEEP_BOND_THRESHOLD = 1000
    const val LEGENDARY_BOND_THRESHOLD = 1300

    /**
     * Maps total relationship points to discrete relationship level (`-3..5`).
     *
     * Negative tiers (`-1` At Odds `-149..-1`, `-2` Grudge `-299..-150`, `-3` Antagonistic `<= -300`)
     * mirror the in-game profile bar independently of [HeroRelationType] category (`HOSTILE` vs `STRANGER`).
     */
    fun pointsToLevel(points: Int): Int = when {
        points >= LEGENDARY_BOND_THRESHOLD -> 5
        points >= DEEP_BOND_THRESHOLD -> 4
        points >= CLOSE_FRIEND_THRESHOLD -> 3
        points >= FRIEND_THRESHOLD -> 2
        points >= ACQUAINTANCE_THRESHOLD -> 1
        points > AT_ODDS_MAX_POINTS -> 0
        points > GRUDGE_THRESHOLD -> -1
        points > ANTAGONISTIC_THRESHOLD -> -2
        else -> -3
    }

    fun stageForPoints(points: Int): HeroRelationType = when {
        points >= CLOSE_FRIEND_THRESHOLD -> HeroRelationType.CLOSE_FRIEND
        points >= FRIEND_THRESHOLD -> HeroRelationType.FRIEND
        points >= ACQUAINTANCE_THRESHOLD -> HeroRelationType.ACQUAINTANCE
        else -> HeroRelationType.STRANGER
    }

    /**
     * Returns true only for score-driven friendship tiers (`STRANGER`..`CLOSE_FRIEND`).
     *
     * Fixed bonds (`SWORN_SIBLING`, `LOVER`, `SPOUSE`, `PARENT`, `CHILD`, `SIBLING`), `RIVAL`, and
     * game-native `HOSTILE` are immutable under point-based stage updates so a single metric delta
     * never silently overwrites explicit hostility or milestone bonds.
     */
    fun isMutableFriendshipStage(type: HeroRelationType): Boolean = when (type) {
        HeroRelationType.STRANGER,
        HeroRelationType.ACQUAINTANCE,
        HeroRelationType.FRIEND,
        HeroRelationType.CLOSE_FRIEND,
        -> true

        HeroRelationType.SWORN_SIBLING,
        HeroRelationType.LOVER,
        HeroRelationType.SPOUSE,
        HeroRelationType.PARENT,
        HeroRelationType.CHILD,
        HeroRelationType.SIBLING,
        HeroRelationType.RIVAL,
        HeroRelationType.HOSTILE,
        -> false
    }

    fun updateStage(relationship: Relationship): Relationship {
        if (!isMutableFriendshipStage(relationship.type)) {
            return relationship
        }
        val nextType = stageForPoints(relationship.metrics.total)
        return if (nextType == relationship.type) relationship else relationship.copy(type = nextType)
    }

    fun transitionCommand(
        previous: Relationship,
        updated: Relationship,
        nextCommandId: () -> CommandId,
    ): SetRelationCommand? {
        if (updated.type == previous.type) return null
        return SetRelationCommand(
            commandId = nextCommandId(),
            pair = updated.pair,
            relationType = updated.type,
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
