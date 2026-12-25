package io.github.hvtklab.heroai.server.domain.social.feature.decay

import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MonthlyDecayProcessorTest {
    @Test
    fun decaysEachMetricIndependentlyAfter372DaysAndEmitsCommandsOnlyForPlayerPairs() {
        val processor = MonthlyDecayProcessor()
        val player = HeroId("a")
        val friendPair = HeroPair.of(player, HeroId("b"))
        val npcLoverPair = HeroPair.of(HeroId("c"), HeroId("d"))
        val recentPair = HeroPair.of(player, HeroId("e"))

        val outcomes = processor.process(
            currentGameDay = 1_000,
            relationships = listOf(
                Relationship(
                    pair = friendPair,
                    metrics = RelationMetrics(
                        favor = 1_200, // 5
                        respect = 480, // 2
                        gratitude = 100, // min 1
                        approval = 0, // 0
                    ),
                    stage = RelationStage.BEST_FRIEND,
                    lastInteractionDay = 600, // 400 > 372
                ),
                Relationship(
                    pair = npcLoverPair,
                    specialRole = SpecialRelationType.LOVER,
                    metrics = RelationMetrics(favor = 0, respect = 600, gratitude = 240, approval = 10),
                    lastInteractionDay = 600,
                ),
                Relationship(
                    pair = recentPair,
                    metrics = RelationMetrics(favor = 500),
                    stage = RelationStage.FRIEND,
                    lastInteractionDay = 628, // 372 <= 372 -> no decay yet
                ),
            ),
            playerHeroId = player,
        )

        assertEquals(2, outcomes.size)

        val friendDecay = outcomes[0]
        assertEquals(friendPair, friendDecay.updated.pair)
        assertEquals(RelationMetrics(favor = -5, respect = -2, gratitude = -1, approval = 0), friendDecay.delta)
        assertEquals(RelationMetrics(favor = 1_195, respect = 478, gratitude = 99, approval = 0), friendDecay.updated.metrics)
        val cmd = friendDecay.commands.single() as AdjustRelationMetricsCommand
        assertEquals(friendDecay.delta, cmd.delta)

        val npcLoverDecay = outcomes[1]
        assertEquals(npcLoverPair, npcLoverDecay.updated.pair)
        assertEquals(RelationMetrics(favor = 0, respect = -3, gratitude = -1, approval = -1), npcLoverDecay.delta)
        assertEquals(RelationMetrics(favor = 0, respect = 597, gratitude = 239, approval = 9), npcLoverDecay.updated.metrics)
        assertTrue(npcLoverDecay.commands.isEmpty())
    }

    @Test
    fun appliesHysteresisOnDecayRetainingFriendAt299AndDemotingBelow150() {
        val processor = MonthlyDecayProcessor()
        val retainPair = HeroPair.of(HeroId("c"), HeroId("d"))
        val demotePair = HeroPair.of(HeroId("e"), HeroId("f"))

        val outcomes = processor.process(
            currentGameDay = 1_000,
            relationships = listOf(
                Relationship(
                    pair = retainPair,
                    metrics = RelationMetrics(favor = 300),
                    stage = RelationStage.FRIEND,
                    lastInteractionDay = 100,
                ),
                Relationship(
                    pair = demotePair,
                    metrics = RelationMetrics(favor = 150),
                    stage = RelationStage.FRIEND,
                    lastInteractionDay = 100,
                ),
            ),
            playerHeroId = HeroId("a"),
        )

        val retained = outcomes.first { it.updated.pair == retainPair }
        assertEquals(RelationStage.FRIEND, retained.updated.aToB.stage)
        assertTrue(retained.commands.isEmpty())

        val demoted = outcomes.first { it.updated.pair == demotePair }
        assertEquals(RelationStage.NONE, demoted.updated.aToB.stage)
        assertTrue(demoted.commands.isEmpty())
    }

    @Test
    fun exemptsSwornSiblingsSpousesAndBloodRelatives() {
        val processor = MonthlyDecayProcessor()
        val protectedRoles = listOf(
            SpecialRelationType.SWORN_BOND,
            SpecialRelationType.SPOUSE,
            SpecialRelationType.FATHER,
            SpecialRelationType.CHILD,
            SpecialRelationType.BROTHER,
        )
        val relationships = protectedRoles.mapIndexed { idx, role ->
            Relationship(
                pair = HeroPair.of(HeroId("a"), HeroId("p_$idx")),
                specialRole = role,
                metrics = RelationMetrics(favor = 1_200),
                lastInteractionDay = 100,
            )
        }

        val outcomes = processor.process(currentGameDay = 1_000, relationships = relationships, playerHeroId = HeroId("a"))
        assertTrue(outcomes.isEmpty())
    }
}
