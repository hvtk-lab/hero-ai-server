package io.github.hvtklab.heroai.server.domain.social.feature.interaction

import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.bridge.event.HeroStats
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityCalculator
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityReasonCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CompatibilityFactionAndClampTest {
    @Test
    fun addsSameFactionBonusAndOmitsWhenDifferentOrNull() {
        val shuA = HeroSnapshot(
            heroId = HeroId("a"),
            name = "A",
            factionId = FactionId("shu"),
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine", "LikeBook", "LikeHorse"),
        )
        val shuB = HeroSnapshot(
            heroId = HeroId("b"),
            name = "B",
            factionId = FactionId("shu"),
            stats = HeroStats(valor = 90),
            traits = listOf("likewine", "likebook", "likehorse"),
        )
        val weiC = shuB.copy(heroId = HeroId("c"), factionId = FactionId("wei"))
        val freeD = shuB.copy(heroId = HeroId("d"), factionId = null)

        // +12 same track + 18 hobbies + 10 same faction = 40
        val sameFactionEval = CompatibilityCalculator.evaluate(shuA, shuB)
        assertEquals(40, sameFactionEval.score)
        assertEquals(CompatibilityReasonCode.SAME_FACTION, sameFactionEval.reasons.last().code)
        assertEquals(CompatibilityReasonCode.SAME_FACTION.delta, sameFactionEval.reasons.last().delta)

        // +12 same track + 18 hobbies = 30
        val diffFactionEval = CompatibilityCalculator.evaluate(shuA, weiC)
        assertEquals(30, diffFactionEval.score)
        assertTrue(diffFactionEval.reasons.none { it.code == CompatibilityReasonCode.SAME_FACTION })

        val nullFactionEval = CompatibilityCalculator.evaluate(shuA, freeD)
        assertEquals(30, nullFactionEval.score)
    }

    @Test
    fun scoresAlwaysRemainWithinBounds() {
        val a = HeroSnapshot(
            heroId = HeroId("a"),
            name = "A",
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine", "Proud"),
        )
        val b = HeroSnapshot(
            heroId = HeroId("b"),
            name = "B",
            stats = HeroStats(valor = 40),
            traits = listOf("HateWine", "Proud", "Jealous", "Indifferent"),
        )

        val eval = CompatibilityCalculator.evaluate(a, b)
        assertTrue(eval.score in -100..100)
        assertEquals(eval.reasons.sumOf { it.delta }, eval.score)
    }
}
