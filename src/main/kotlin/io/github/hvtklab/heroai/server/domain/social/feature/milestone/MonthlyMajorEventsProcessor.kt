package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.bridge.event.DayTickEvent
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityCalculator
import io.github.hvtklab.heroai.server.domain.social.compatibility.PairCompatibility
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.MonthlyMajorEventsResult
import io.github.hvtklab.heroai.server.domain.social.model.MonthlyRound
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.seeding.nativePlayerBonds
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import kotlin.random.Random
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
class MonthlyMajorEventsProcessor(
    private val random: Random = Random.Default,
    private val maxSwornSiblings: Int = SocialSettings.DEFAULT_MAX_SWORN_SIBLINGS,
    private val nextCommandId: () -> CommandId = { CommandId("cmd-${Uuid.generateV7()}") },
    private val settings: SocialSettings? = null,
) {
    internal fun withSettings(snapshot: SocialSettings) =
        MonthlyMajorEventsProcessor(random, maxSwornSiblings, nextCommandId, snapshot)

    /**
     * Evaluates monthly major relationship milestones (Sworn Brotherhood, Confession, Marriage,
     * and Love Rival / Shared Crush prompts) across eligible pairs in [event].
     *
     * Complexity: Time `O(H + R log R + C * H)`, Space `O(H + R)` where `H = event.heroes.size`,
     * `R = existingRelationships.size`, and `C <= R` is the number of candidate pairs >= 600 points.
     */
    fun process(
        event: DayTickEvent,
        existingRelationships: Map<HeroPair, Relationship>,
        playerHeroId: HeroId?,
        activePendingChoices: List<PendingChoiceContext> = emptyList(),
        playerBondsSynced: Boolean = false,
        markedCrushes: Set<HeroId> = emptySet(),
    ): MonthlyMajorEventsResult {
        val round = MonthlyRound(event, existingRelationships, playerHeroId, activePendingChoices, nextCommandId, markedCrushes)
        val romance = RomanceEligibility(random, settings?.maxRomanceAgeGap ?: SocialSettings.DEFAULT_ROMANCE_AGE_GAP)
        val sworn = SwornBrotherhoodHandler(random, settings?.maxSwornSiblings ?: maxSwornSiblings)
        val working = round.working
        if (playerHeroId != null && !playerBondsSynced) {
            for (bond in nativePlayerBonds(event.heroes, playerHeroId, working)) {
                working[bond.pair] = bond
                round.modifiedPairs += bond.pair
            }
        }

        val candidates = working.values
            .filter { rel ->
                rel.metrics.total >= MIN_CANDIDATE_POINTS &&
                    rel.cooldownUntilMonthIndex <= round.currentMonthIndex &&
                    MilestoneEligibility.isMajorEventEligibleStage(rel.type)
            }
            .shuffled(random)

        for (candidate in candidates) {
            val current = working[candidate.pair] ?: continue
            val heroA = round.heroById[current.pair.heroA] ?: continue
            val heroB = round.heroById[current.pair.heroB] ?: continue

            if (MilestoneEligibility.areBloodRelatives(heroA, heroB, current.type)) continue
            if (MilestoneEligibility.areAlreadyNativeSwornOrSpouse(heroA, heroB, playerHeroId)) continue

            val totalCompat = PairCompatibility(
                base = CompatibilityCalculator.evaluate(heroA, heroB),
                dynamic = current.compatibility,
            ).total

            if (romance.tryResolve(round, current, heroA, heroB, totalCompat)) continue

            // A rejected romance can consume the opportunity for an oath this month.
            val refreshed = working[candidate.pair] ?: continue
            if (refreshed.cooldownUntilMonthIndex > round.currentMonthIndex) continue
            sworn.tryResolve(round, refreshed, heroA, heroB, totalCompat)
        }

        return MonthlyMajorEventsResult(
            updatedRelationships = round.modifiedPairs.mapNotNull { working[it] },
            commands = round.commands,
            pendingChoices = round.pendingChoices,
            memories = round.memories,
        )
    }

    companion object {
        const val MIN_CANDIDATE_POINTS = 600
        const val REJECTION_COOLDOWN_MONTHS = BondRules.REJECTION_COOLDOWN_MONTHS
    }
}
