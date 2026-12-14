package io.github.hvtklab.heroai.server.domain.social.feature.interaction

import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.bridge.event.HeroStats
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityCalculator
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityReasonCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CompatibilityTrackTest {
    @Test
    fun rewardsComplementaryMartialAndCivilTracksWhenTierDiffAtMostOne() {
        val vanguard = hero("a", isCivil = false, stats = HeroStats(leadership = 70, valor = 90, will = 70))
        val strategist = hero("b", isCivil = true, stats = HeroStats(intelligence = 90, politics = 70, charm = 70))

        val eval = CompatibilityCalculator.evaluate(vanguard, strategist)

        assertEquals(18, eval.score)
        assertEquals(listOf(CompatibilityReasonCode.COMPLEMENTARY_TRACK), eval.reasons.map { it.code })
    }

    @Test
    fun rewardsSameTrackMoreThanSameBranch() {
        val vanguardA = hero("a", isCivil = false, stats = HeroStats(leadership = 60, valor = 90, will = 60))
        val vanguardB = hero("b", isCivil = false, stats = HeroStats(leadership = 60, valor = 88, will = 60))
        val commander = hero("c", isCivil = false, stats = HeroStats(leadership = 88, valor = 60, will = 60))

        val sameTrack = CompatibilityCalculator.evaluate(vanguardA, vanguardB)
        val sameBranch = CompatibilityCalculator.evaluate(vanguardA, commander)

        assertEquals(12, sameTrack.score)
        assertEquals(listOf(CompatibilityReasonCode.SAME_TRACK), sameTrack.reasons.map { it.code })
        assertEquals(6, sameBranch.score)
        assertEquals(listOf(CompatibilityReasonCode.SAME_BRANCH), sameBranch.reasons.map { it.code })
        assertTrue(sameTrack.score > sameBranch.score)
    }

    @Test
    fun penalizesModerateAndLargeTierGaps() {
        val tier4 = hero("a", isCivil = false, stats = HeroStats(leadership = 50, valor = 90, will = 50))
        val tier2 = hero("b", isCivil = false, stats = HeroStats(leadership = 40, valor = 55, will = 40))
        val tier1 = hero("c", isCivil = false, stats = HeroStats(leadership = 30, valor = 40, will = 30))

        val gap2 = CompatibilityCalculator.evaluate(tier4, tier2)
        val gap3 = CompatibilityCalculator.evaluate(tier4, tier1)

        assertEquals(-6, gap2.score)
        assertEquals(listOf(CompatibilityReasonCode.TIER_GAP_MODERATE), gap2.reasons.map { it.code })
        assertEquals(-14, gap3.score)
        assertEquals(listOf(CompatibilityReasonCode.TIER_GAP_LARGE), gap3.reasons.map { it.code })
    }

    private fun hero(
        id: String,
        isCivil: Boolean,
        stats: HeroStats,
    ) = HeroSnapshot(
        heroId = HeroId(id),
        name = id,
        isCivil = isCivil,
        stats = stats,
    )
}
