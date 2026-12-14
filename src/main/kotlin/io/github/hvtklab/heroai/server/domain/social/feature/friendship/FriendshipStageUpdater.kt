package io.github.hvtklab.heroai.server.domain.social.feature.friendship

import io.github.hvtklab.heroai.contract.bridge.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.server.domain.social.compatibility.addBattle
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.Relationship

object FriendshipStageUpdater {
    fun pointsToLevel(points: Int) = FriendshipStages.pointsToLevel(points)
    fun stageForPoints(points: Int) = FriendshipStages.stageForPoints(points)
    fun isMutableFriendshipStage(type: HeroRelationType) = FriendshipStages.isMutableFriendshipStage(type)
    fun updateStage(relationship: Relationship) = FriendshipStages.updateStage(relationship)

    fun afterBattle(
        existing: Relationship,
        delta: RelationMetrics,
        compatibilityDelta: Int,
        gameDay: Int,
    ): Relationship = updateStage(
        existing.copy(
            metrics = existing.metrics + delta,
            compatibility = existing.compatibility.addBattle(compatibilityDelta),
            lastInteractionDay = gameDay,
        ),
    )

    fun transitionCommand(
        previous: Relationship,
        updated: Relationship,
        nextCommandId: () -> CommandId,
    ): SetRelationCommand? = FriendshipStages.transitionCommand(previous, updated, nextCommandId)
}
