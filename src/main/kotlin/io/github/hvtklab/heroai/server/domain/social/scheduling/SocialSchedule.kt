package io.github.hvtklab.heroai.server.domain.social.scheduling

import kotlin.math.roundToInt

internal class SocialSchedule(intervalDays: Int, interactionsPerYear: Int) {
    private val intervalDays = intervalDays.coerceAtLeast(1)
    private val interactionsPerYear = interactionsPerYear.coerceAtLeast(1)

    fun scheduledGameDays(
        currentGameDay: Int,
        lastSocialGameDay: Int,
        maxSteps: Int = MAX_CATCHUP_STEPS_PER_TICK,
    ): List<Int> {
        val step = intervalDays
        if (currentGameDay <= lastSocialGameDay) return emptyList()
        val totalSteps = (currentGameDay - lastSocialGameDay) / step
        if (totalSteps <= 0) return emptyList()
        val boundedSteps = minOf(totalSteps, maxSteps.coerceAtLeast(1))
        val firstIndex = totalSteps - boundedSteps + 1
        return (firstIndex..totalSteps).map { idx -> lastSocialGameDay + idx * step }
    }

    fun computePairQuota(eligibleHeroCount: Int): Int {
        if (eligibleHeroCount < 2) return 0
        val stepsPerYear = DAYS_PER_YEAR / intervalDays
        val raw = ((eligibleHeroCount * interactionsPerYear) / (2.0 * stepsPerYear)).roundToInt()
        return raw.coerceIn(1, eligibleHeroCount / 2)
    }

    companion object {
        const val DEFAULT_INTERVAL_DAYS = 7
        const val MAX_CATCHUP_STEPS_PER_TICK = 8
        const val DEFAULT_INTERACTIONS_PER_HERO_PER_YEAR = 15
        const val DAYS_PER_YEAR = 360.0
    }
}
