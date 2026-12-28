package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityCalculator
import io.github.hvtklab.heroai.server.domain.social.compatibility.PairCompatibility
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.DirectedKinshipEdge
import io.github.hvtklab.heroai.server.domain.social.model.KinshipGraph
import io.github.hvtklab.heroai.server.domain.social.model.MonthlyMajorEventsResult
import io.github.hvtklab.heroai.server.domain.social.model.MonthlyRound
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.seeding.nativePlayerBonds
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import io.github.hvtklab.heroai.server.logging.DiagLog
import kotlin.random.Random
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import org.slf4j.Logger

@OptIn(ExperimentalUuidApi::class)
class MonthlyMajorEventsProcessor(
    private val random: Random = Random.Default,
    private val maxSwornSiblings: Int = SocialSettings.DEFAULT_MAX_SWORN_SIBLINGS,
    private val nextCommandId: () -> CommandId = { CommandId("cmd-${Uuid.generateV7()}") },
    private val settings: SocialSettings? = null,
    private val log: Logger = DiagLog.social,
) {
    internal fun withSettings(snapshot: SocialSettings) =
        MonthlyMajorEventsProcessor(random, maxSwornSiblings, nextCommandId, snapshot, log)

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
        severedPairs: Set<HeroPair> = emptySet(),
        persistedKinshipEdges: Collection<DirectedKinshipEdge> = emptyList(),
        persistedClans: Map<HeroId, Set<String>> = emptyMap(),
    ): MonthlyMajorEventsResult {
        val kinshipGraph = KinshipGraph.build(
            heroes = event.heroes,
            persistedEdges = persistedKinshipEdges,
            relationships = existingRelationships.values,
            persistedClans = persistedClans,
        )
        val round = MonthlyRound(
            event,
            existingRelationships,
            playerHeroId,
            activePendingChoices,
            nextCommandId,
            log,
            markedCrushes,
            severedPairs,
            kinshipGraph,
        )
        val showNpcNotifications = settings?.showNpcMilestoneNotifications ?: true
        val romance = RomanceEligibility(
            random,
            settings?.maxRomanceAgeGap ?: SocialSettings.DEFAULT_ROMANCE_AGE_GAP,
            settings?.allowPlayerRomanceProposals ?: true,
            showNpcNotifications,
        )
        val sworn = SwornBrotherhoodHandler(
            random,
            settings?.maxSwornSiblings ?: maxSwornSiblings,
            settings?.allowPlayerSwornProposals ?: true,
            showNpcNotifications,
        )
        val working = round.working
        if (playerHeroId != null && !playerBondsSynced) {
            for (bond in nativePlayerBonds(event.heroes, playerHeroId, working)) {
                working[bond.pair] = bond
                round.modifiedPairs += bond.pair
            }
        }

        var cooldownSkipped = 0
        for (rel in working.values) {
            if (rel.mutualPoints < MIN_CANDIDATE_POINTS ||
                rel.cooldownUntilMonthIndex <= round.currentMonthIndex ||
                !MilestoneEligibility.isMajorEventEligibleStage(rel.specialRole)
            ) {
                continue
            }
            val heroA = round.heroById[rel.pair.heroA] ?: continue
            val heroB = round.heroById[rel.pair.heroB] ?: continue
            if (MilestoneEligibility.areBloodRelatives(heroA, heroB, rel.specialRole, rel, playerHeroId, round.kinshipGraph)) continue
            if (MilestoneEligibility.areAlreadyNativeSwornOrSpouse(heroA, heroB, playerHeroId)) continue
            cooldownSkipped++
            val effPts = MilestoneEligibility.effectivePoints(rel, heroA, heroB, playerHeroId)
            val totalCompat = PairCompatibility(
                base = CompatibilityCalculator.evaluate(heroA, heroB),
                dynamic = rel.compatibility,
            ).total
            val involvesPlayer = MilestoneEligibility.getPlayerNpcPartner(heroA, heroB, playerHeroId) != null
            log.info(
                DiagLog.line(
                    "milestone_blocked",
                    "milestone" to "ANY",
                    "reason" to "cooldown",
                    "pair" to "${rel.pair.heroA.value}:${rel.pair.heroB.value}",
                    "involvesPlayer" to involvesPlayer,
                    "effPts" to effPts,
                    "totalCompat" to totalCompat,
                    "cooldownUntilMonthIndex" to rel.cooldownUntilMonthIndex,
                    "monthIndex" to round.currentMonthIndex,
                ),
            )
        }

        val candidates = working.values
            .filter { rel ->
                rel.mutualPoints >= MIN_CANDIDATE_POINTS &&
                    rel.cooldownUntilMonthIndex <= round.currentMonthIndex &&
                    MilestoneEligibility.isMajorEventEligibleStage(rel.specialRole)
            }
            .shuffled(random)

        for (candidate in candidates) {
            val current = working[candidate.pair] ?: continue
            val heroA = round.heroById[current.pair.heroA]
            val heroB = round.heroById[current.pair.heroB]
            if (heroA == null || heroB == null) {
                log.debug(
                    DiagLog.line(
                        "milestone_skipped",
                        "reason" to "hero_missing_from_roster",
                        "pair" to "${current.pair.heroA.value}:${current.pair.heroB.value}",
                    ),
                )
                continue
            }

            if (MilestoneEligibility.areBloodRelatives(heroA, heroB, current.specialRole, current, playerHeroId, round.kinshipGraph)) {
                log.debug(
                    DiagLog.line(
                        "milestone_skipped",
                        "reason" to "blood_relative",
                        "pair" to "${current.pair.heroA.value}:${current.pair.heroB.value}",
                    ),
                )
                continue
            }
            if (MilestoneEligibility.areAlreadyNativeSwornOrSpouse(heroA, heroB, playerHeroId)) {
                log.debug(
                    DiagLog.line(
                        "milestone_skipped",
                        "reason" to "already_native_sworn_or_spouse",
                        "pair" to "${current.pair.heroA.value}:${current.pair.heroB.value}",
                    ),
                )
                continue
            }

            val totalCompat = PairCompatibility(
                base = CompatibilityCalculator.evaluate(heroA, heroB),
                dynamic = current.compatibility,
            ).total

            if (romance.tryResolve(round, current, heroA, heroB, totalCompat)) continue

            // A rejected romance can consume the opportunity for an oath this month.
            val refreshed = working[candidate.pair] ?: continue
            if (refreshed.cooldownUntilMonthIndex > round.currentMonthIndex) {
                log.debug(
                    DiagLog.line(
                        "milestone_skipped",
                        "milestone" to "SWORN",
                        "reason" to "same_month_romance_cooldown",
                        "pair" to "${refreshed.pair.heroA.value}:${refreshed.pair.heroB.value}",
                        "cooldownUntilMonthIndex" to refreshed.cooldownUntilMonthIndex,
                    ),
                )
                continue
            }
            sworn.tryResolve(round, refreshed, heroA, heroB, totalCompat)
        }

        val completedCount = round.commands.count { it is SetRelationCommand }
        log.info(
            DiagLog.line(
                "monthly_milestones_summary",
                "monthIndex" to round.currentMonthIndex,
                "totalPairs" to working.size,
                "candidatesEvaluated" to candidates.size,
                "cooldownSkipped" to cooldownSkipped,
                "milestonesCompleted" to completedCount,
                "promptsQueued" to round.pendingChoices.size,
                "commandsQueued" to round.commands.size,
            ),
        )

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
