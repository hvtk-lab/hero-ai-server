package io.github.hvtklab.heroai.server.domain.social.feature.friendship

import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.server.domain.social.compatibility.addBattle
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.NativeSocialRules
import io.github.hvtklab.heroai.server.domain.social.model.Relationship

object FriendshipStageUpdater {
    fun pointsToLevel(
        points: Int,
        stage: RelationStage? = null,
        bond: BondType? = null,
    ) = FriendshipStages.pointsToLevel(points, stage, bond)

    fun levelForPoints(
        points: Int,
        stage: RelationStage? = null,
        bond: BondType? = null,
    ) = FriendshipStages.levelForPoints(points, stage, bond)

    fun stageForPoints(points: Int, oppositeSex: Boolean = false) =
        FriendshipStages.stageForPoints(points, oppositeSex)

    fun isMutableFriendshipStage(bond: BondType?) =
        FriendshipStages.isMutableFriendshipStage(bond)

    fun updateStage(
        relationship: Relationship,
        heroA: HeroSnapshot? = null,
        heroB: HeroSnapshot? = null,
    ) = FriendshipStages.updateStage(relationship, heroA, heroB)

    fun afterBattle(
        existing: Relationship,
        delta: RelationMetrics,
        compatibilityDelta: Int,
        gameDay: Int,
        heroA: HeroSnapshot? = null,
        heroB: HeroSnapshot? = null,
    ): Relationship {
        val nextA = NativeSocialRules.applyMetricDelta(existing.aToB, delta, heroA, heroB, existing.bond).updated
        val nextB = NativeSocialRules.applyMetricDelta(existing.bToA, delta, heroB, heroA, existing.bond).updated
        return existing.copy(
            aToB = nextA,
            bToA = nextB,
            compatibility = existing.compatibility.addBattle(compatibilityDelta),
            lastInteractionDay = gameDay,
        )
    }

    fun transitionCommand(
        previous: Relationship,
        updated: Relationship,
        nextCommandId: () -> CommandId,
    ): SetRelationCommand? = FriendshipStages.transitionCommand(previous, updated, nextCommandId)
}
