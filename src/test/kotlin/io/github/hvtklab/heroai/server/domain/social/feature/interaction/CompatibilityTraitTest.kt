package io.github.hvtklab.heroai.server.domain.social.feature.interaction

import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.bridge.event.HeroStats
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityCalculator
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityReasonCode
import kotlin.test.Test
import kotlin.test.assertEquals

class CompatibilityTraitTest {
    @Test
    fun rewardsSharedGameHobbiesUpToCapIgnoringCaseAndUnknownTraits() {
        val a = hero(
            id = "a",
            traits = listOf("LikeWine", "LikeBook", "LikeHorse", "Curious", "UnrelatedTrait"),
        )
        val b = hero(
            id = "b",
            traits = listOf("likewine", "likebook", "likehorse", "curious", "unrelatedtrait"),
        )

        // Same track +12, 3 hobbies * 6 = 18 (capped at 18) -> 30
        val eval = CompatibilityCalculator.evaluate(a, b)
        assertEquals(30, eval.score)
        assertEquals(3, eval.reasons.count { it.code == CompatibilityReasonCode.SHARED_HOBBY })
    }

    @Test
    fun penalizesWineClashMutualPrideJealousyAndIndifference() {
        val highTierProudWineJealous = hero(
            id = "a",
            stats = HeroStats(leadership = 50, valor = 90, will = 50), // tier 4
            traits = listOf("LikeWine", "Proud"),
        )
        val lowTierProudHateWineJealousIndiff = hero(
            id = "b",
            stats = HeroStats(leadership = 40, valor = 55, will = 40), // tier 2 -> gap2 (-6)
            traits = listOf("HateWine", "Proud", "Jealous", "Indifferent"),
        )

        val eval = CompatibilityCalculator.evaluate(highTierProudWineJealous, lowTierProudHateWineJealousIndiff)

        // -6 (gap 2) - 12 (wine) - 10 (proud) - 10 (jealous of higher tier) - 4 (indifferent) = -42
        assertEquals(-42, eval.score)
        assertEquals(
            setOf(
                CompatibilityReasonCode.TIER_GAP_MODERATE,
                CompatibilityReasonCode.WINE_CLASH,
                CompatibilityReasonCode.MUTUAL_PRIDE,
                CompatibilityReasonCode.JEALOUS_OF_HIGHER_TIER,
                CompatibilityReasonCode.INDIFFERENT_TEMPERAMENT,
            ),
            eval.reasons.map { it.code }.toSet(),
        )
    }

    private fun hero(
        id: String,
        stats: HeroStats = HeroStats(),
        traits: List<String>,
    ) = HeroSnapshot(
        heroId = HeroId(id),
        name = id,
        stats = stats,
        traits = traits,
    )
}
