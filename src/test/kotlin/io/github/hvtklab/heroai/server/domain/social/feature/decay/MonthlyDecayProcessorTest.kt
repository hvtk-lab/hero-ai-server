package io.github.hvtklab.heroai.server.domain.social.feature.decay

import io.github.hvtklab.heroai.contract.bridge.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.bridge.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.HeroId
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
                    type = HeroRelationType.CLOSE_FRIEND,
                    metrics = RelationMetrics(
                        favor = 1_200, // 5
                        respect = 480, // 2
                        gratitude = 100, // min 1
                        approval = 0, // 0
                    ),
                    lastInteractionDay = 600, // 400 > 372
                ),
                Relationship(
                    pair = npcLoverPair,
                    type = HeroRelationType.LOVER,
                    metrics = RelationMetrics(favor = 0, respect = 600, gratitude = 240, approval = 10),
                    lastInteractionDay = 600,
                ),
                Relationship(
                    pair = recentPair,
                    type = HeroRelationType.FRIEND,
                    metrics = RelationMetrics(favor = 500),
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
    fun emitsSetRelationCommandWhenDecayDropsStageBelowThresholdForNpcPair() {
        val processor = MonthlyDecayProcessor()
        val npcPair = HeroPair.of(HeroId("c"), HeroId("d"))
        val outcomes = processor.process(
            currentGameDay = 1_000,
            relationships = listOf(
                Relationship(
                    pair = npcPair,
                    type = HeroRelationType.FRIEND,
                    metrics = RelationMetrics(favor = 300),
                    lastInteractionDay = 100,
                ),
            ),
            playerHeroId = HeroId("a"),
        )

        val outcome = outcomes.single()
        assertEquals(HeroRelationType.ACQUAINTANCE, outcome.updated.type)
        val setCmd = outcome.commands.single() as SetRelationCommand
        assertEquals(npcPair, setCmd.pair)
        assertEquals(HeroRelationType.ACQUAINTANCE, setCmd.relationType)
    }

    @Test
    fun exemptsSwornSiblingsSpousesAndBloodRelatives() {
        val processor = MonthlyDecayProcessor()
        val protectedTypes = listOf(
            HeroRelationType.SWORN_SIBLING,
            HeroRelationType.SPOUSE,
            HeroRelationType.PARENT,
            HeroRelationType.CHILD,
            HeroRelationType.SIBLING,
        )
        val relationships = protectedTypes.mapIndexed { idx, rel ->
            Relationship(
                pair = HeroPair.of(HeroId("a"), HeroId("p_$idx")),
                type = rel,
                metrics = RelationMetrics(favor = 1_200),
                lastInteractionDay = 100,
            )
        }

        val outcomes = processor.process(currentGameDay = 1_000, relationships = relationships, playerHeroId = HeroId("a"))
        assertTrue(outcomes.isEmpty())
    }
}
