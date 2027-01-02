package io.github.hvtklab.heroai.server.domain.social

import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MonthlyMajorEventsProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.model.MajorEventMemory
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.seeding.HistoricalRelationSeeder
import io.github.hvtklab.heroai.server.domain.social.seeding.nativePlayerBonds
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings

internal data class SocialClock(
    val lastSocialGameDay: Int,
    val lastDecayMonthIndex: Int,
    val historicalSeeded: Boolean,
)

/** A transaction replays these in order. A pair can change in several phases on the same day. */
internal sealed interface SocialChange {
    data class Bonds(val updatedRelationships: List<Relationship>) : SocialChange
    data class Journal(val day: Int, val memory: MajorEventMemory) : SocialChange
    data class Commands(val commands: List<ServerCommand>) : SocialChange
    data class Choices(val pendingChoices: List<PendingChoiceContext>) : SocialChange
}

internal data class SocialDayDiff(
    val changes: List<SocialChange>,
    val nextSocialGameDay: Int,
    val nextDecayMonthIndex: Int,
    val historicalSeeded: Boolean,
)

/** One tick uses the same settings snapshot for planning, all catch-up rounds and monthly rules. */
internal class SocialDayTickCoordinator(
    private val seeder: HistoricalRelationSeeder,
    private val daily: DailySocialProcessor,
    private val decay: MonthlyDecayProcessor,
    private val milestones: MonthlyMajorEventsProcessor,
) {
    fun plan(event: DayTickEvent, clock: SocialClock, settings: SocialSettings?): Tick {
        val rounds = settings?.let(daily::withSettings) ?: daily
        return Tick(event, clock, rounds, settings)
    }

    internal inner class Tick(
        private val event: DayTickEvent,
        private val clock: SocialClock,
        private val rounds: DailySocialProcessor,
        private val settings: SocialSettings?,
    ) {
        private val day = event.date.gameDay
        private val scheduled = rounds.scheduledGameDays(day, clock.lastSocialGameDay)
        private val monthly = event.date.inWholeMonths > clock.lastDecayMonthIndex
        val hasRoster = event.heroes.isNotEmpty()
        val needsAllBonds = monthly || scheduled.isNotEmpty() || (hasRoster && !clock.historicalSeeded)
        val needsChoices = monthly && hasRoster

        fun withEffectiveDeceased(deceasedHeroIds: Set<HeroId>?): Tick =
            if (deceasedHeroIds === event.deceasedHeroIds) {
                this
            } else {
                Tick(event.copy(deceasedHeroIds = deceasedHeroIds), clock, rounds, settings)
            }

        fun seedIfNeeded(existing: Map<HeroPair, Relationship>): List<Relationship> =
            if (hasRoster && !clock.historicalSeeded) {
                seeder.seed(event.heroes, existing, day, event.deceasedHeroIds)
            } else {
                emptyList()
            }

        fun process(
            player: HeroId,
            existing: Map<HeroPair, Relationship>,
            pendingMetricPairs: Set<HeroPair>,
            activeChoices: List<PendingChoiceContext>,
            markedCrushes: Set<HeroId> = emptySet(),
            pendingBondPairs: Set<HeroPair> = emptySet(),
            severedPairs: Set<HeroPair> = emptySet(),
            familyEvidence: PreparedFamilyEvidence? = null,
            alreadySeeded: Boolean = false,
            pendingRepairs: Set<HeroPair> = emptySet(),
            audit: ((String) -> Unit)? = null,
        ): SocialDayDiff {
            val bonds = existing.toMutableMap()
            val changes = mutableListOf<SocialChange>()
            if (hasRoster) {
                val synced = linkedMapOf<HeroPair, Relationship>()
                if (!clock.historicalSeeded && !alreadySeeded) {
                    seeder.seed(event.heroes, existing, day, event.deceasedHeroIds).associateByTo(synced) { it.pair }
                    bonds.putAll(synced)
                }
                // The game may have sampled the roster before applying an unacknowledged metric or bond command.
                for (bond in nativePlayerBonds(event.heroes, player, bonds, pendingMetricPairs, pendingBondPairs)) {
                    synced[bond.pair] = bond
                }
                if (synced.isNotEmpty()) {
                    bonds.putAll(synced)
                    changes += SocialChange.Bonds(synced.values.toList())
                }
            }

            val touched = linkedSetOf<HeroPair>()
            for (step in scheduled) {
                for (visit in rounds.process(event, bonds, player, step)) {
                    val pair = visit.updated.pair
                    if (pair in pendingRepairs) continue
                    bonds[pair] = visit.updated
                    touched += pair
                    val memory = MajorEventMemory(
                        category = visit.memoryCategory,
                        content = visit.memoryContent,
                        cityId = visit.cityId,
                        participantIds = pair.toList(),
                        primaryReasonCode = visit.primaryReasonCode,
                        reasonDetails = visit.reasonDetails,
                    )
                    changes += SocialChange.Journal(step, memory)
                    if (visit.commands.isNotEmpty()) changes += SocialChange.Commands(visit.commands)
                }
            }
            if (touched.isNotEmpty()) changes += SocialChange.Bonds(touched.map(bonds::getValue))
            if (monthly) {
                // Freeze both directions until the result arrives, including decay and monthly milestones.
                pendingRepairs.forEach(bonds::remove)
                processMonth(player, bonds, activeChoices, markedCrushes, severedPairs + pendingRepairs, familyEvidence, changes, audit)
            }
            return SocialDayDiff(
                changes = changes,
                nextSocialGameDay = scheduled.lastOrNull() ?: clock.lastSocialGameDay,
                nextDecayMonthIndex = if (monthly) event.date.inWholeMonths else clock.lastDecayMonthIndex,
                historicalSeeded = clock.historicalSeeded || hasRoster,
            )
        }

        private fun processMonth(
            player: HeroId,
            bonds: Map<HeroPair, Relationship>,
            activeChoices: List<PendingChoiceContext>,
            markedCrushes: Set<HeroId>,
            severedPairs: Set<HeroPair>,
            familyEvidence: PreparedFamilyEvidence?,
            changes: MutableList<SocialChange>,
            audit: ((String) -> Unit)?,
        ) {
            // Match findActiveByCampaign after weekly writes. Decay preserves this order for the shuffle.
            val ordered = bonds.values.sortedWith(
                compareByDescending<Relationship> { it.metrics.total }
                    .thenBy { it.pair.heroA.value }
                    .thenBy { it.pair.heroB.value },
            )
            val monthlyDecay = settings?.let(decay::withSettings) ?: decay
            val decays = monthlyDecay.process(day, ordered, player)
            if (decays.isNotEmpty()) {
                changes += SocialChange.Bonds(decays.map { it.updated })
                changes += SocialChange.Commands(decays.flatMap { it.commands })
            }
            if (!hasRoster) return

            val current = ordered.associateByTo(linkedMapOf()) { it.pair }
            for (loss in decays) current[loss.updated.pair] = loss.updated
            val major = settings?.let(milestones::withSettings) ?: milestones
            val result = major.process(
                event,
                current,
                player,
                activeChoices,
                playerBondsSynced = true,
                markedCrushes = markedCrushes,
                severedPairs = severedPairs,
                familyEvidence = familyEvidence,
                audit = audit,
            )
            if (result.updatedRelationships.isNotEmpty()) changes += SocialChange.Bonds(result.updatedRelationships)
            for (memory in result.memories) changes += SocialChange.Journal(day, memory)
            if (result.pendingChoices.isNotEmpty()) changes += SocialChange.Choices(result.pendingChoices)
            if (result.commands.isNotEmpty()) changes += SocialChange.Commands(result.commands)
        }
    }
}
