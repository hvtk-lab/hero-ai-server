package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.bridge.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.bridge.event.DayTickEvent
import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.bridge.event.HeroStats
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.HeroGender
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SwornBrotherhoodHandlerTest {
    @Test
    fun npcSwornBrotherhoodTriggersAtHighPointsAndCompat() {
        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = Random(1),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val faction = FactionId("shu")
        val a = HeroSnapshot(
            heroId = HeroId("hero_a"),
            name = "Hero A",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 25,
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine"),
        )
        val b = HeroSnapshot(
            heroId = HeroId("hero_b"),
            name = "Hero B",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 24,
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine"),
        )
        val pair = HeroPair.of(a.heroId, b.heroId)
        fun evaluate(second: HeroSnapshot) = processor.process(
            event = DayTickEvent(GameDate(190, 6, 1), listOf(a, second)),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    type = HeroRelationType.CLOSE_FRIEND,
                    metrics = RelationMetrics(favor = 1250),
                    compatibility = DynamicCompatibility(battle = 9, social = 3),
                ),
            ),
            playerHeroId = null,
        )

        // A reverse-only native tie must suppress an otherwise eligible oath.
        for (tie in listOf(HeroRelationType.SIBLING, HeroRelationType.SWORN_SIBLING, HeroRelationType.SPOUSE)) {
            val blocked = evaluate(b.copy(nativeRelations = mapOf(a.heroId to tie)))
            assertTrue(blocked.commands.isEmpty())
            assertTrue(blocked.updatedRelationships.isEmpty())
            assertTrue(blocked.memories.isEmpty())
        }
        val result = evaluate(b)
        val updated = result.updatedRelationships.single()
        assertEquals(HeroRelationType.SWORN_SIBLING, updated.type)
        val setCmd = result.commands.filterIsInstance<SetRelationCommand>().single()
        assertEquals(HeroRelationType.SWORN_SIBLING, setCmd.relationType)
        assertEquals(1, result.memories.size)
    }
}
