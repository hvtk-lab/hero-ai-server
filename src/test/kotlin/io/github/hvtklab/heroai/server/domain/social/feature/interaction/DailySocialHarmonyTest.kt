package io.github.hvtklab.heroai.server.domain.social.feature.interaction

import io.github.hvtklab.heroai.contract.bridge.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.bridge.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.bridge.event.DayTickEvent
import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.bridge.event.HeroStats
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ProvinceId
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DailySocialHarmonyTest {
    @Test
    fun increasesAffinityAndSocialCompatUncappedAndSkipsCommandsForNpcPairs() {
        val harmonySeed = findHarmonySeed()
        val processor = DailySocialProcessor(random = Random(harmonySeed))
        val prov = ProvinceId("prov_xu")
        val faction = FactionId("shu")

        val a = HeroSnapshot(
            heroId = HeroId("hero_a"),
            name = "Hero A",
            factionId = faction,
            provinceId = prov,
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine"),
        )
        val b = HeroSnapshot(
            heroId = HeroId("hero_b"),
            name = "Hero B",
            factionId = faction,
            provinceId = prov,
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine"),
        )
        val pair = HeroPair.of(a.heroId, b.heroId)
        val existing = mapOf(
            pair to Relationship(
                pair = pair,
                type = HeroRelationType.CLOSE_FRIEND,
                metrics = RelationMetrics(favor = 1390),
                compatibility = DynamicCompatibility(social = 5),
            ),
        )

        val outcomes = processor.process(
            event = DayTickEvent(GameDate(190, 5, 8), listOf(a, b)),
            existingRelationships = existing,
            playerHeroId = null,
        )

        assertEquals(1, outcomes.size)
        val outcome = outcomes.single()
        assertEquals(SocialInteractionKind.HARMONY, outcome.kind)
        assertTrue(outcome.delta.favor >= 6)
        assertEquals(1390 + outcome.delta.favor, outcome.updated.metrics.total)
        assertEquals(DynamicCompatibility.MAX_SOCIAL, outcome.updated.compatibility.social)
        assertEquals(MemoryCategory.SOCIAL, outcome.memoryCategory)
        assertTrue(outcome.commands.isEmpty())
    }

    @Test
    fun emitsAdjustAndNotificationCommandsForPlayerHarmonyWithoutCap() {
        val harmonySeed = findHarmonySeed()
        val prov = ProvinceId("prov_xu")
        val a = HeroSnapshot(heroId = HeroId("hero_a"), name = "A", provinceId = prov)
        val b = HeroSnapshot(heroId = HeroId("hero_b"), name = "B", provinceId = prov)
        val pair = HeroPair.of(a.heroId, b.heroId)

        val existing = mapOf(
            pair to Relationship(
                pair = pair,
                type = HeroRelationType.LOVER,
                metrics = RelationMetrics(favor = 1850),
            ),
        )
        val outcome = DailySocialProcessor(random = Random(harmonySeed)).process(
            event = DayTickEvent(GameDate(190, 5, 8), listOf(a, b)),
            existingRelationships = existing,
            playerHeroId = a.heroId,
        ).single()

        assertEquals(1850 + outcome.delta.favor, outcome.updated.metrics.total)
        val adj = outcome.commands.filterIsInstance<AdjustRelationMetricsCommand>().single()
        assertEquals(outcome.delta, adj.delta)
        assertEquals(1, outcome.commands.filterIsInstance<ShowNotificationCommand>().size)
    }

    private fun findHarmonySeed(): Int = (1..200).first { seed ->
        val r = Random(seed)
        r.nextInt(2) // swapIdx
        r.nextDouble() // roll
        r.nextInt(100) >= 50
    }
}
