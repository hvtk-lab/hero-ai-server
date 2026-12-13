package io.github.hvtklab.heroai.server.domain.social

import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.HeroId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SocialSettingsTest {
    @Test
    fun normalizesOutOfRangeSettings() {
        val normalized = SocialSettings(
            interactionsPerHeroPerYear = 99,
            socialIntervalDays = 1,
            maxSwornSiblings = 50,
            maxRomanceAgeGap = 2,
            annualDecayRatePercent = -5,
            conflictLevel = ConflictLevel.HIGH,
        ).normalized()

        assertEquals(30, normalized.interactionsPerHeroPerYear)
        assertEquals(3, normalized.socialIntervalDays)
        assertEquals(10, normalized.maxSwornSiblings)
        assertEquals(5, normalized.maxRomanceAgeGap)
        assertEquals(0, normalized.annualDecayRatePercent)
        assertEquals(ConflictLevel.HIGH, normalized.conflictLevel)
    }

    @Test
    fun dailySocialProcessorReadsUpdatedSettingsLive() {
        val store = SocialSettingsStore()
        val processor = DailySocialProcessor(random = Random(1), settingsProvider = { store.current() })

        assertEquals(15, store.current().interactionsPerHeroPerYear)
        assertEquals(44, processor.computePairQuota(300))
        assertFalse(processor.shouldRun(currentGameDay = 104, lastSocialGameDay = 100))

        store.update(
            SocialSettings(
                interactionsPerHeroPerYear = 24,
                socialIntervalDays = 4,
                conflictLevel = ConflictLevel.HIGH,
            ),
        )

        assertTrue(processor.shouldRun(currentGameDay = 104, lastSocialGameDay = 100))
        assertEquals(40, processor.computePairQuota(300))

        val heroA = HeroSnapshot(heroId = HeroId("a"), name = "A")
        val heroB = HeroSnapshot(heroId = HeroId("b"), name = "B")
        val rel = Relationship(pair = HeroPair.of(heroA.heroId, heroB.heroId), type = HeroRelationType.STRANGER)
        val highChance = processor.computeArgueChance(heroA, heroB, rel, totalCompat = 0)
        store.update(SocialSettings(conflictLevel = ConflictLevel.LOW))
        val lowChance = processor.computeArgueChance(heroA, heroB, rel, totalCompat = 0)
        assertTrue(highChance > lowChance)
    }

    @Test
    fun monthlyDecayStopsWhenAnnualDecayRateIsZero() {
        val store = SocialSettingsStore()
        val processor = MonthlyDecayProcessor(settingsProvider = { store.current() })
        val rel = Relationship(
            pair = HeroPair.of(HeroId("a"), HeroId("b")),
            type = HeroRelationType.FRIEND,
            metrics = RelationMetrics(favor = 500),
            lastInteractionDay = 100,
        )

        assertEquals(1, processor.process(currentGameDay = 600, relationships = listOf(rel)).size)
        store.update(SocialSettings(annualDecayRatePercent = 0))
        assertTrue(processor.process(currentGameDay = 600, relationships = listOf(rel)).isEmpty())
    }
}
