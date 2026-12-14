package io.github.hvtklab.heroai.server.domain.social.feature.friendship

import io.github.hvtklab.heroai.contract.bridge.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.server.domain.social.model.Relationship

object FriendshipStageUpdater {
    const val ACQUAINTANCE_THRESHOLD = 100
    const val FRIEND_THRESHOLD = 300
    const val CLOSE_FRIEND_THRESHOLD = 600
    const val DEEP_BOND_THRESHOLD = 1000
    const val LEGENDARY_BOND_THRESHOLD = 1300

    fun pointsToLevel(points: Int): Int = when {
        points >= LEGENDARY_BOND_THRESHOLD -> 5
        points >= DEEP_BOND_THRESHOLD -> 4
        points >= CLOSE_FRIEND_THRESHOLD -> 3
        points >= FRIEND_THRESHOLD -> 2
        points >= ACQUAINTANCE_THRESHOLD -> 1
        else -> 0
    }

    fun stageForPoints(points: Int): HeroRelationType = when {
        points >= CLOSE_FRIEND_THRESHOLD -> HeroRelationType.CLOSE_FRIEND
        points >= FRIEND_THRESHOLD -> HeroRelationType.FRIEND
        points >= ACQUAINTANCE_THRESHOLD -> HeroRelationType.ACQUAINTANCE
        else -> HeroRelationType.STRANGER
    }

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
