package io.github.hvtklab.heroai.server.domain.social

import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ProvinceId
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MonthlyMajorEventsProcessor
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.seeding.HistoricalRelationSeeder
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettingsStore
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SocialDayTickCoordinatorTest {
    private val date = GameDate(192, 3, 10)
    private val player = HeroId("player")
    private val npc = HeroId("npc")
    private val pair = HeroPair.of(player, npc)
    private val coordinator = SocialDayTickCoordinator(
        HistoricalRelationSeeder(), DailySocialProcessor(Random(40)),
        MonthlyDecayProcessor(), MonthlyMajorEventsProcessor(Random(40)),
    )

    @Test
    fun pendingDeltaBlocksBothReconciliationAndMonthlyResync() {
        val hero = HeroSnapshot(heroId = npc, name = "NPC", nativePlayerMetrics = RelationMetrics(favor = 100))
        val event = DayTickEvent(date, listOf(hero))
        val clock = SocialClock(date.gameDay, date.inWholeMonths - 1, historicalSeeded = true)
        val existing = mapOf(pair to Relationship(pair, metrics = RelationMetrics(favor = 120)))
        val tick = coordinator.plan(event, clock, null)
        val pending = tick.process(player, existing, setOf(pair), emptyList())
        assertTrue(pending.changes.isEmpty())
        assertEquals(date.inWholeMonths, pending.nextDecayMonthIndex)
        val applied = tick.process(player, existing, emptySet(), emptyList())
        val sync = applied.changes.filterIsInstance<SocialChange.Bonds>().single()
        assertEquals(100, sync.updatedRelationships.single().metrics.favor)
        assertEquals(120, existing.getValue(pair).metrics.favor)
    }

    @Test
    fun pendingRepairFreezesBothDirectionsThroughCatchUp() {
        val other = HeroId("other")
        val target = HeroPair.of(npc, other)
        val heroes = listOf(npc, other).map { HeroSnapshot(it, it.value, provinceId = ProvinceId("p")) }
        val clock = SocialClock(date.gameDay - 7, date.inWholeMonths - 1, historicalSeeded = true)
        val tick = coordinator.plan(DayTickEvent(date, heroes), clock, SocialSettings(socialIntervalDays = 3))
        val bonds = mapOf(target to Relationship(target, metrics = RelationMetrics(favor = 900)))
        val waiting = tick.process(player, bonds, emptySet(), emptyList(), pendingRepairs = setOf(target))
        assertTrue(waiting.changes.isEmpty())
        assertTrue(tick.process(player, bonds, emptySet(), emptyList()).changes.isNotEmpty())
    }

    @Test
    fun catchUpUsesPlannedIntervalAndReportsJournalBeforeCommandsAndFinalBonds() {
        val heroes = listOf(player, npc).map {
            HeroSnapshot(heroId = it, name = it.value, provinceId = ProvinceId("p"))
        }
        val store = SocialSettingsStore(SocialSettings(socialIntervalDays = 3))
        val clock = SocialClock(date.gameDay - 7, date.inWholeMonths - 1, historicalSeeded = false)
        val tick = coordinator.plan(DayTickEvent(date, heroes), clock, store.current())
        store.update(SocialSettings(socialIntervalDays = 30))
        val diff = tick.process(player, emptyMap(), emptySet(), emptyList())
        assertEquals(listOf(date.gameDay - 4, date.gameDay - 1), diff.changes.filterIsInstance<SocialChange.Journal>().map { it.day })
        assertEquals(
            listOf(SocialChange.Journal::class, SocialChange.Commands::class, SocialChange.Journal::class,
                SocialChange.Commands::class, SocialChange.Bonds::class),
            diff.changes.map { it::class },
        )
        assertEquals(date.gameDay - 1, diff.nextSocialGameDay)
        assertTrue(diff.historicalSeeded)
    }

    @Test
    fun emptyRosterStillAdvancesClockAndDecaysInDatabaseOrderWithoutSeeding() {
        val clock = SocialClock(date.gameDay - 7, date.inWholeMonths - 1, historicalSeeded = false)
        val tick = coordinator.plan(DayTickEvent(date, emptyList()), clock, null)
        val pairs = listOf("z", "b", "a").map { HeroPair.of(player, HeroId(it)) }
        val input = pairs.associateWith {
            Relationship(it, metrics = RelationMetrics(favor = if (it == pairs.first()) 50 else 80), lastInteractionDay = 1)
        }
        val diff = tick.process(player, input, emptySet(), emptyList())
        val losses = diff.changes.filterIsInstance<SocialChange.Bonds>().single()
        assertEquals(pairs.reversed(), losses.updatedRelationships.map { it.pair })
        assertEquals(date.gameDay, diff.nextSocialGameDay)
        assertFalse(diff.historicalSeeded)
        assertFalse(tick.needsChoices)
    }
}
