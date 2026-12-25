package io.github.hvtklab.heroai.server.domain.social.settings

import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.server.domain.social.model.RelationType
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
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
    fun dailySocialProcessorKeepsSnapshotUntilNextTick() {
        val store = SocialSettingsStore()
        val processor = DailySocialProcessor(random = Random(1)).withSettings(store.current())

        assertEquals(15, store.current().interactionsPerHeroPerYear)
        assertEquals(44, processor.computePairQuota(300))
        assertFalse(processor.scheduledGameDays(currentGameDay = 104, lastSocialGameDay = 100).isNotEmpty())

        store.update(
            SocialSettings(
                interactionsPerHeroPerYear = 24,
                socialIntervalDays = 4,
                conflictLevel = ConflictLevel.HIGH,
            ),
        )

        val updated = processor.withSettings(store.current())
        assertEquals(44, processor.computePairQuota(300))
        assertTrue(updated.scheduledGameDays(currentGameDay = 104, lastSocialGameDay = 100).isNotEmpty())
        assertEquals(40, updated.computePairQuota(300))

        val heroA = HeroSnapshot(heroId = HeroId("a"), name = "A")
        val heroB = HeroSnapshot(heroId = HeroId("b"), name = "B")
        val rel = Relationship(pair = HeroPair.of(heroA.heroId, heroB.heroId), type = RelationType.STRANGER)
        val highChance = updated.computeArgueChance(heroA, heroB, rel, totalCompat = 0)
        store.update(SocialSettings(conflictLevel = ConflictLevel.LOW))
        val lowChance = processor.withSettings(store.current()).computeArgueChance(heroA, heroB, rel, totalCompat = 0)
        assertTrue(highChance > lowChance)
    }

    @Test
    fun monthlyDecayStopsWhenAnnualDecayRateIsZero() {
        val store = SocialSettingsStore()
        val processor = MonthlyDecayProcessor()
        val rel = Relationship(
            pair = HeroPair.of(HeroId("a"), HeroId("b")),
            type = RelationType.FRIEND,
            metrics = RelationMetrics(favor = 500),
            lastInteractionDay = 100,
        )

        assertEquals(1, processor.process(currentGameDay = 600, relationships = listOf(rel)).size)
        store.update(SocialSettings(annualDecayRatePercent = 0))
        assertTrue(processor.withSettings(store.current()).process(currentGameDay = 600, relationships = listOf(rel)).isEmpty())
    }
}
