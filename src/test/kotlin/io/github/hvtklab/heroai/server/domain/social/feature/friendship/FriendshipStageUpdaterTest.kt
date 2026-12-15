package io.github.hvtklab.heroai.server.domain.social.feature.friendship

import io.github.hvtklab.heroai.contract.bridge.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FriendshipStageUpdaterTest {
    @Test
    fun mapsPointsToExpectedStagesAndLevels() {
        assertEquals(-3, FriendshipStageUpdater.pointsToLevel(-500))
        assertEquals(-3, FriendshipStageUpdater.pointsToLevel(-300))
        assertEquals(-2, FriendshipStageUpdater.pointsToLevel(-299))
        assertEquals(-2, FriendshipStageUpdater.pointsToLevel(-193))
        assertEquals(-2, FriendshipStageUpdater.pointsToLevel(-160))
        assertEquals(-2, FriendshipStageUpdater.pointsToLevel(-150))
        assertEquals(-1, FriendshipStageUpdater.pointsToLevel(-149))
        assertEquals(-1, FriendshipStageUpdater.pointsToLevel(-1))
        assertEquals(0, FriendshipStageUpdater.pointsToLevel(0))
        assertEquals(0, FriendshipStageUpdater.pointsToLevel(99))
        assertEquals(1, FriendshipStageUpdater.pointsToLevel(100))
        assertEquals(2, FriendshipStageUpdater.pointsToLevel(300))
        assertEquals(3, FriendshipStageUpdater.pointsToLevel(600))
        assertEquals(4, FriendshipStageUpdater.pointsToLevel(1000))
        assertEquals(5, FriendshipStageUpdater.pointsToLevel(1300))

        assertEquals(HeroRelationType.STRANGER, FriendshipStageUpdater.stageForPoints(-300))
        assertEquals(HeroRelationType.STRANGER, FriendshipStageUpdater.stageForPoints(-160))
        assertEquals(HeroRelationType.STRANGER, FriendshipStageUpdater.stageForPoints(99))
        assertEquals(HeroRelationType.ACQUAINTANCE, FriendshipStageUpdater.stageForPoints(100))
        assertEquals(HeroRelationType.FRIEND, FriendshipStageUpdater.stageForPoints(300))
        assertEquals(HeroRelationType.CLOSE_FRIEND, FriendshipStageUpdater.stageForPoints(600))
        assertEquals(HeroRelationType.CLOSE_FRIEND, FriendshipStageUpdater.stageForPoints(1100))
    }

    @Test
    fun emitsSetRelationCommandForNpcAndPlayerPairsOnlyOnStageChange() {
        val npcPair = HeroPair.of(HeroId("npc_a"), HeroId("npc_b"))
        val before = Relationship(
            pair = npcPair,
            type = HeroRelationType.STRANGER,
            metrics = RelationMetrics(favor = 120),
        )
        val after = FriendshipStageUpdater.updateStage(before)
        assertEquals(HeroRelationType.ACQUAINTANCE, after.type)

        val cmd = FriendshipStageUpdater.transitionCommand(before, after) { CommandId("cmd_1") }
        assertEquals(
            SetRelationCommand(
                commandId = CommandId("cmd_1"),
                pair = npcPair,
                relationType = HeroRelationType.ACQUAINTANCE,
            ),
            cmd,
        )

        val unchanged = FriendshipStageUpdater.updateStage(after)
        assertNull(FriendshipStageUpdater.transitionCommand(after, unchanged) { CommandId("cmd_2") })
    }

    @Test
    fun preservesMilestoneBloodRivalAndHostileRelationTypes() {
        val pair = HeroPair.of(HeroId("a"), HeroId("b"))
        val protected = listOf(
            HeroRelationType.LOVER,
            HeroRelationType.SWORN_SIBLING,
            HeroRelationType.SPOUSE,
            HeroRelationType.PARENT,
            HeroRelationType.CHILD,
            HeroRelationType.SIBLING,
            HeroRelationType.RIVAL,
            HeroRelationType.HOSTILE,
        )
        for (type in protected) {
            val rel = Relationship(pair = pair, type = type, metrics = RelationMetrics(favor = 1500))
            assertEquals(type, FriendshipStageUpdater.updateStage(rel).type)
        }

        val hostileNegative = Relationship(
            pair = pair,
            type = HeroRelationType.HOSTILE,
            metrics = RelationMetrics(favor = -193),
        )
        assertEquals(-2, hostileNegative.level)
        assertEquals(HeroRelationType.HOSTILE, FriendshipStageUpdater.updateStage(hostileNegative).type)

        val strangerGrudge = Relationship(
            pair = pair,
            type = HeroRelationType.STRANGER,
            metrics = RelationMetrics(favor = -160),
        )
        assertEquals(-2, strangerGrudge.level)
        assertEquals(HeroRelationType.STRANGER, FriendshipStageUpdater.updateStage(strangerGrudge).type)
    }
}
