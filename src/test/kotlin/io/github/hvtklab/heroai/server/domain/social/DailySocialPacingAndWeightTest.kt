package io.github.hvtklab.heroai.server.domain.social

import io.github.hvtklab.heroai.contract.bridge.event.DayTickEvent
import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ProvinceId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DailySocialPacingAndWeightTest {
    @Test
    fun catchUpPreservesPairOrderRollsAndPlayerCommands() {
        val heroes = (1..6).map {
            HeroSnapshot(heroId = HeroId("h$it"), name = "Officer $it", provinceId = ProvinceId("p1"))
        }
        var id = 0
        val processor = DailySocialProcessor(Random(40), nextCommandId = { CommandId("cmd-${++id}") })
            .withSettings(SocialSettings(socialIntervalDays = 15, interactionsPerHeroPerYear = 24, conflictLevel = ConflictLevel.HIGH))
        val event = DayTickEvent(GameDate(190, 4, 15), heroes)
        val bonds = mutableMapOf<HeroPair, Relationship>()
        val rounds = processor.scheduledGameDays(130, 100).flatMap { day ->
            processor.process(event, bonds, heroes.first().heroId, day).onEach { bonds[it.updated.pair] = it.updated }
        }
        val trace = rounds.map {
            val pair = it.updated.pair
            val commands = it.commands.joinToString { cmd -> "${cmd.commandId.value} ${cmd::class.simpleName}" }
            "${it.updated.lastInteractionDay} ${pair.heroA.value}/${pair.heroB.value} ${it.delta.favor} [$commands]"
        }
        assertEquals(
            listOf(
                "115 h1/h4 33 [cmd-1 AdjustRelationMetricsCommand, cmd-2 ShowNotificationCommand]",
                "115 h5/h6 32 []",
                "115 h2/h3 0 []",
                "130 h3/h4 37 []",
                "130 h5/h6 -15 []",
                "130 h1/h2 34 [cmd-3 AdjustRelationMetricsCommand, cmd-4 ShowNotificationCommand]",
            ),
            trace,
        )
    }

    @Test
    fun runsOnlyAfterConfiguredSevenDayInterval() {
        val processor = DailySocialProcessor(random = Random(1))

        assertFalse(processor.scheduledGameDays(currentGameDay = 100, lastSocialGameDay = 100).isNotEmpty())
        assertFalse(processor.scheduledGameDays(currentGameDay = 106, lastSocialGameDay = 100).isNotEmpty())
        assertTrue(processor.scheduledGameDays(currentGameDay = 107, lastSocialGameDay = 100).isNotEmpty())
        assertTrue(processor.scheduledGameDays(currentGameDay = 120, lastSocialGameDay = 100).isNotEmpty())
    }

    @Test
    fun scalesPairQuotaByEligibleHeroCountAndClampsSafely() {
        val processor = DailySocialProcessor(random = Random(1))

        assertEquals(0, processor.computePairQuota(1))
        assertEquals(1, processor.computePairQuota(2))
        // 300 heroes * 15 / (2 * (360/7)) = 4500 / 102.857 = 44
        assertEquals(44, processor.computePairQuota(300))
    }

    @Test
    fun multipliesWeightForSameCityAndSameFactionEvenWithFogOfWar() {
        val processor = DailySocialProcessor(random = Random(1))

        val baseline = processor.computeCandidateWeight(
            points = 0,
            totalCompat = 40,
            isCourting = false,
            sameCity = false,
            sameFaction = false,
        )
        val sameFactionOnly = processor.computeCandidateWeight(
            points = 0,
            totalCompat = 40,
            isCourting = false,
            sameCity = false,
            sameFaction = true,
        )
        val sameCityAndFaction = processor.computeCandidateWeight(
            points = 0,
            totalCompat = 40,
            isCourting = false,
            sameCity = true,
            sameFaction = true,
        )

        assertEquals(1.0, baseline, 0.0001)
        assertEquals(1.35, sameFactionOnly, 0.0001)
        assertEquals(2.025, sameCityAndFaction, 0.0001)
    }

    @Test
    fun allowsProtectedFamilyAndSwornRelationsInSocialPoolWithoutDoubleBooking() {
        val processor = DailySocialProcessor(random = Random(7))
        val prov = ProvinceId("prov_xu")
        val a = HeroSnapshot(heroId = HeroId("a"), name = "A", provinceId = prov)
        val b = HeroSnapshot(heroId = HeroId("b"), name = "B", provinceId = prov)
        val c = HeroSnapshot(heroId = HeroId("c"), name = "C", provinceId = prov)

        val pairs = mapOf(
            HeroPair.of(a.heroId, b.heroId) to Relationship(
                pair = HeroPair.of(a.heroId, b.heroId),
                type = HeroRelationType.SWORN_SIBLING,
            ),
            HeroPair.of(a.heroId, c.heroId) to Relationship(
                pair = HeroPair.of(a.heroId, c.heroId),
                type = HeroRelationType.SPOUSE,
            ),
            HeroPair.of(b.heroId, c.heroId) to Relationship(
                pair = HeroPair.of(b.heroId, c.heroId),
                type = HeroRelationType.SIBLING,
            ),
        )

        val outcomes = processor.process(
            event = DayTickEvent(GameDate(190, 3, 8), listOf(a, b, c)),
            existingRelationships = pairs,
        )
        assertEquals(1, outcomes.size)
    }

    @Test
    fun schedulesMissedSevenDayStepsAndCapsCatchUp() {
        val processor = DailySocialProcessor(random = Random(1))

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
