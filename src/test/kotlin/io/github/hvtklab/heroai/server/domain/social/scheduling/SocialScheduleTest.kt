package io.github.hvtklab.heroai.server.domain.social.scheduling

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SocialScheduleTest {
    @Test
    fun runsOnlyAfterConfiguredSevenDayInterval() {
        val processor = SocialSchedule(SocialSchedule.DEFAULT_INTERVAL_DAYS, SocialSchedule.DEFAULT_INTERACTIONS_PER_HERO_PER_YEAR)

        assertFalse(processor.scheduledGameDays(currentGameDay = 100, lastSocialGameDay = 100).isNotEmpty())
        assertFalse(processor.scheduledGameDays(currentGameDay = 106, lastSocialGameDay = 100).isNotEmpty())
        assertTrue(processor.scheduledGameDays(currentGameDay = 107, lastSocialGameDay = 100).isNotEmpty())
        assertTrue(processor.scheduledGameDays(currentGameDay = 120, lastSocialGameDay = 100).isNotEmpty())
    }

    @Test
    fun scalesPairQuotaByEligibleHeroCountAndClampsSafely() {
        val processor = SocialSchedule(SocialSchedule.DEFAULT_INTERVAL_DAYS, SocialSchedule.DEFAULT_INTERACTIONS_PER_HERO_PER_YEAR)

        assertEquals(0, processor.computePairQuota(1))
        assertEquals(1, processor.computePairQuota(2))
        // 300 heroes * 15 / (2 * (360/7)) = 4500 / 102.857 = 44
        assertEquals(44, processor.computePairQuota(300))
    }

    @Test
    fun schedulesMissedSevenDayStepsAndCapsCatchUp() {
        val processor = SocialSchedule(SocialSchedule.DEFAULT_INTERVAL_DAYS, SocialSchedule.DEFAULT_INTERACTIONS_PER_HERO_PER_YEAR)

        assertEquals(emptyList(), processor.scheduledGameDays(currentGameDay = 106, lastSocialGameDay = 100))
        assertEquals(listOf(107), processor.scheduledGameDays(currentGameDay = 107, lastSocialGameDay = 100))
        assertEquals(listOf(107, 114), processor.scheduledGameDays(currentGameDay = 117, lastSocialGameDay = 100))
        assertEquals(listOf(107, 114, 121), processor.scheduledGameDays(currentGameDay = 121, lastSocialGameDay = 100))
        assertEquals(
            listOf(149, 156, 163, 170, 177, 184, 191, 198),
            processor.scheduledGameDays(currentGameDay = 200, lastSocialGameDay = 100),
        )
    }
}
