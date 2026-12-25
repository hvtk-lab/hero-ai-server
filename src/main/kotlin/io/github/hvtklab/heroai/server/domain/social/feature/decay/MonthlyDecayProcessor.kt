package io.github.hvtklab.heroai.server.domain.social.feature.decay

import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import kotlin.math.roundToInt
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
class MonthlyDecayProcessor(
    private val nextCommandId: () -> CommandId = { CommandId("cmd-${Uuid.generateV7()}") },
    private val settings: SocialSettings? = null,
) {
    internal fun withSettings(snapshot: SocialSettings) =
        MonthlyDecayProcessor(nextCommandId, snapshot)

    /**
     * Evaluates monthly per-metric affinity decay for non-protected pairs inactive for more than
     * [INACTIVITY_DAYS_THRESHOLD] days (12 full `GameDate` months), decaying both `aToB` and `bToA`
     * stances independently with hysteresis demotion.
     *
     * Complexity: Time `O(R)`, Space `O(D)` where `R = relationships.size` and `D <= R` is the number of decayed pairs.
     */
    fun process(
        currentGameDay: Int,
        relationships: List<Relationship>,
        playerHeroId: HeroId? = null,
    ): List<MonthlyDecayOutcome> {
        val ratePercent = settings?.annualDecayRatePercent ?: DEFAULT_ANNUAL_DECAY_RATE_PERCENT
        if (ratePercent <= 0) return emptyList()
        val annualRate = ratePercent / 100.0
        val outcomes = mutableListOf<MonthlyDecayOutcome>()

        for (relationship in relationships) {
            if (relationship.isProtectedFromDecay) continue
            if (relationship.lastInteractionDay <= 0) continue
            if ((currentGameDay - relationship.lastInteractionDay) <= INACTIVITY_DAYS_THRESHOLD) continue

            val deltaA = decayDelta(relationship.aToB.metrics, annualRate)
            val deltaB = decayDelta(relationship.bToA.metrics, annualRate)
            if (deltaA == RelationMetrics() && deltaB == RelationMetrics()) continue

            val decayed = relationship.copy(
                aToB = relationship.aToB.copy(metrics = relationship.aToB.metrics + deltaA),
                bToA = relationship.bToA.copy(metrics = relationship.bToA.metrics + deltaB),
            )
            val updated = FriendshipStages.updateStage(decayed)
            val involvesPlayer = playerHeroId != null &&
                (relationship.pair.heroA == playerHeroId || relationship.pair.heroB == playerHeroId)
            val commands = mutableListOf<ServerCommand>()
            if (involvesPlayer && deltaA != RelationMetrics()) {
                commands += AdjustRelationMetricsCommand(
                    commandId = nextCommandId(),
                    pair = relationship.pair,
                    delta = deltaA,
                )
            }
            FriendshipStages.transitionCommand(relationship, updated, nextCommandId)?.let { commands += it }

            outcomes += MonthlyDecayOutcome(
                updated = updated,
                delta = deltaA,
                commands = commands,
            )
        }

        return outcomes
    }

    private fun decayDelta(metrics: RelationMetrics, annualRate: Double): RelationMetrics {
        val favorDrop = decayMetric(metrics.favor, annualRate)
        val respectDrop = decayMetric(metrics.respect, annualRate)
        val gratitudeDrop = decayMetric(metrics.gratitude, annualRate)
        val approvalDrop = decayMetric(metrics.approval, annualRate)
        return RelationMetrics(
            favor = -favorDrop,
            respect = -respectDrop,
            gratitude = -gratitudeDrop,
            approval = -approvalDrop,
        )
    }

    private fun decayMetric(value: Int, annualRate: Double): Int {
        if (value <= 0) return 0
        val planned = maxOf(
            MIN_METRIC_MONTHLY_DECAY,
            (value * annualRate / 12.0).roundToInt(),
        )
        return minOf(value, planned)
    }

    companion object {
        const val INACTIVITY_DAYS_THRESHOLD = 372
        const val DEFAULT_ANNUAL_DECAY_RATE_PERCENT = SocialSettings.DEFAULT_ANNUAL_DECAY_RATE_PERCENT
        const val ANNUAL_DECAY_RATE = 0.05
        const val MIN_METRIC_MONTHLY_DECAY = 1
    }
}
