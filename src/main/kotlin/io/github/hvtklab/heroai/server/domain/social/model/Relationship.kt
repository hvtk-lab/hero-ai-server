package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.server.domain.social.model.RelationType
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.CommandId

data class Relationship(
    val pair: HeroPair,
    val type: RelationType = RelationType.STRANGER,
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
     * mirror the in-game profile bar independently of [RelationType] category (`HOSTILE` vs `STRANGER`).
     */
    fun pointsToLevel(points: Int): Int = levelForPoints(points).tier

    fun levelForPoints(points: Int): RelationLevel = when {
        points >= LEGENDARY_BOND_THRESHOLD -> RelationLevel.BONDED
        points >= DEEP_BOND_THRESHOLD -> RelationLevel.BEST_FRIEND
        points >= CLOSE_FRIEND_THRESHOLD -> RelationLevel.GOOD_FRIEND
        points >= FRIEND_THRESHOLD -> RelationLevel.FRIEND
        points >= ACQUAINTANCE_THRESHOLD -> RelationLevel.ACQUAINTED
        points > AT_ODDS_MAX_POINTS -> RelationLevel.UNACQUAINTED
        points > GRUDGE_THRESHOLD -> RelationLevel.AT_ODDS
        points > ANTAGONISTIC_THRESHOLD -> RelationLevel.GRUDGE
        else -> RelationLevel.ANTAGONISTIC
    }

    fun stageForPoints(points: Int): RelationType = when {
        points >= FRIEND_THRESHOLD -> RelationType.FRIEND
        points >= ACQUAINTANCE_THRESHOLD -> RelationType.ACQUAINTED
        else -> RelationType.STRANGER
    }

    fun isMutableFriendshipStage(type: RelationType): Boolean = when (type) {
        RelationType.STRANGER,
        RelationType.ACQUAINTED,
        RelationType.FRIEND,
        -> true

        RelationType.SWORN_BOND,
        RelationType.BELOVED,
        RelationType.LOVER,
        RelationType.SPOUSE,
        RelationType.FATHER,
        RelationType.MOTHER,
        RelationType.CHILDREN,
        RelationType.BROTHER,
        RelationType.SISTER,
        RelationType.HOSTILE,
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
        val special = updated.type.toSpecialRelationTypeOrNull() ?: return null
        return SetRelationCommand(
            commandId = nextCommandId(),
            pair = updated.pair,
            relation = special,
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
