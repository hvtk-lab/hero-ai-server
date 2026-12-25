package io.github.hvtklab.heroai.server.domain.social.feature.friendship

import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FriendshipStageUpdaterTest {
    @Test
    fun mapsPointsToSixNegativeAndPositiveNativeLevelsAndStages() {
        assertEquals(-6, FriendshipStageUpdater.pointsToLevel(-950))
        assertEquals(-6, FriendshipStageUpdater.pointsToLevel(-900))
        assertEquals(-5, FriendshipStageUpdater.pointsToLevel(-899))
        assertEquals(-5, FriendshipStageUpdater.pointsToLevel(-700))
        assertEquals(-4, FriendshipStageUpdater.pointsToLevel(-699))
        assertEquals(-4, FriendshipStageUpdater.pointsToLevel(-500))
        assertEquals(-3, FriendshipStageUpdater.pointsToLevel(-499))
        assertEquals(-3, FriendshipStageUpdater.pointsToLevel(-300))
        assertEquals(-2, FriendshipStageUpdater.pointsToLevel(-299))
        assertEquals(-2, FriendshipStageUpdater.pointsToLevel(-150))
        assertEquals(-1, FriendshipStageUpdater.pointsToLevel(-149))
        assertEquals(-1, FriendshipStageUpdater.pointsToLevel(-50))
        assertEquals(0, FriendshipStageUpdater.pointsToLevel(-49))
        assertEquals(0, FriendshipStageUpdater.pointsToLevel(0))
        assertEquals(0, FriendshipStageUpdater.pointsToLevel(99))
        assertEquals(1, FriendshipStageUpdater.pointsToLevel(100))
        assertEquals(2, FriendshipStageUpdater.pointsToLevel(300))
        assertEquals(3, FriendshipStageUpdater.pointsToLevel(600))
        assertEquals(4, FriendshipStageUpdater.pointsToLevel(1000))
        assertEquals(5, FriendshipStageUpdater.pointsToLevel(1300))
        assertEquals(6, FriendshipStageUpdater.pointsToLevel(1600, RelationStage.GOOD_BROTHER, SpecialRelationType.SWORN_BOND))
        assertEquals(7, FriendshipStageUpdater.pointsToLevel(2500, RelationStage.BEST_BROTHER, SpecialRelationType.SWORN_BOND))

        assertEquals(RelationLevel.BLOOD_FEUD, FriendshipStageUpdater.levelForPoints(-900))
        assertEquals(RelationLevel.MORTAL_ENEMIES, FriendshipStageUpdater.levelForPoints(-700))
        assertEquals(RelationLevel.BITTER_ENEMIES, FriendshipStageUpdater.levelForPoints(-500))
        assertEquals(RelationLevel.ANTAGONISTIC, FriendshipStageUpdater.levelForPoints(-300))
        assertEquals(RelationLevel.GRUDGE, FriendshipStageUpdater.levelForPoints(-150))
        assertEquals(RelationLevel.AT_ODDS, FriendshipStageUpdater.levelForPoints(-50))

        assertEquals(RelationStage.NONE, FriendshipStageUpdater.stageForPoints(-300))
        assertEquals(RelationStage.NONE, FriendshipStageUpdater.stageForPoints(299))
        assertEquals(RelationStage.FRIEND, FriendshipStageUpdater.stageForPoints(300))
        assertEquals(RelationStage.GOOD_FRIEND, FriendshipStageUpdater.stageForPoints(600))
        assertEquals(RelationStage.BEST_FRIEND, FriendshipStageUpdater.stageForPoints(1100))
    }

    @Test
    fun doesNotEmitSetRelationCommandForOrdinaryFriendshipStagePromotions() {
        val npcPair = HeroPair.of(HeroId("npc_a"), HeroId("npc_b"))
        val before = Relationship(
            pair = npcPair,
            metrics = RelationMetrics(favor = 350),
            stage = RelationStage.NONE,
        )
        val after = FriendshipStageUpdater.updateStage(before)
        assertEquals(RelationStage.FRIEND, after.aToB.stage)
        assertEquals(RelationStage.FRIEND, after.bToA.stage)

        assertNull(FriendshipStageUpdater.transitionCommand(before, after) { CommandId("cmd_1") })
        val unchanged = FriendshipStageUpdater.updateStage(after)
        assertNull(FriendshipStageUpdater.transitionCommand(after, unchanged) { CommandId("cmd_2") })
    }

    @Test
    fun preservesSpecialRolesAndNegativeHostileLevels() {
        val pair = HeroPair.of(HeroId("a"), HeroId("b"))
        for (role in SpecialRelationType.entries) {
            val rel = Relationship(pair = pair, specialRole = role, metrics = RelationMetrics(favor = 1500))
            assertEquals(role, FriendshipStageUpdater.updateStage(rel).specialRole)
        }

        val grudge = Relationship(
            pair = pair,
            metrics = RelationMetrics(favor = -193),
            stage = RelationStage.NONE,
        )
        assertEquals(-2, grudge.level)
        assertNull(FriendshipStageUpdater.updateStage(grudge).specialRole)
        assertEquals(RelationStage.NONE, FriendshipStageUpdater.updateStage(grudge).aToB.stage)
    }
}
