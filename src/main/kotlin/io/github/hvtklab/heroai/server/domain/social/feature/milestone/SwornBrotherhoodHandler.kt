package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.bridge.command.NotificationImportance
import io.github.hvtklab.heroai.contract.bridge.command.PromptPlayerChoiceCommand
import io.github.hvtklab.heroai.contract.bridge.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.bridge.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.JournalMessages
import io.github.hvtklab.heroai.server.domain.social.model.MajorEventMemory
import io.github.hvtklab.heroai.server.domain.social.model.MonthlyRound
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import kotlin.math.roundToInt
import kotlin.random.Random

internal class SwornBrotherhoodHandler(private val random: Random, private val maxSwornSiblings: Int) {
    fun tryResolve(
        round: MonthlyRound,
        relationship: Relationship,
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        totalCompat: Int,
    ): Boolean = with(round) {
        val effPts = MilestoneEligibility.effectivePoints(relationship, heroA, heroB, playerHeroId)
        if (effPts < SWORN_MIN_POINTS) return false
        if (relationship.type == HeroRelationType.LOVER) return false
        if (totalCompat < SWORN_MIN_COMPAT) return false

        if ((heroA.age != null && heroA.age!! < MIN_SWORN_AGE) ||
            (heroB.age != null && heroB.age!! < MIN_SWORN_AGE)
        ) {
            return false
        }

        val playerPartner = MilestoneEligibility.getPlayerNpcPartner(heroA, heroB, playerHeroId)
        val involvesPlayer = playerPartner != null
        val maxSworn = maxSwornSiblings
            .coerceIn(SocialSettings.MIN_SWORN_SIBLINGS, SocialSettings.MAX_SWORN_SIBLINGS)

        if (!MilestoneEligibility.hasSwornSlot(heroA, working, playerHeroId, maxSworn) ||
            !MilestoneEligibility.hasSwornSlot(heroB, working, playerHeroId, maxSworn)
        ) {
            return false
        }

        val prob = 100.0 * (effPts + totalCompat * 6.0 - 1000.0) / 300.0
        val chance = prob.roundToInt().coerceIn(0, 100)
        if (chance <= 0) return false

        if (random.nextInt(100) >= chance) {
            working[relationship.pair] = relationship.copy(
                cooldownUntilMonthIndex = currentMonthIndex + BondRules.REJECTION_COOLDOWN_MONTHS,
            )
            modifiedPairs += relationship.pair
            return false
        }

        if (involvesPlayer) {
            if (playerPartner.heroId in pendingProposalNpcs) return false
            val cmdId = nextCommandId()
            val cityId = playerPartner.cityId
            commands += PromptPlayerChoiceCommand(
                commandId = cmdId,
                title = LocalizedText(
                    templateKey = "social.proposal.sworn.title",
                    params = mapOf("hero" to HeroParam(playerPartner.heroId, playerPartner.name)),
                    fallbackText = "Sworn Brotherhood with ${playerPartner.name}",
                ),
                description = LocalizedText(
                    templateKey = "social.proposal.sworn.body",
                    params = mapOf("hero" to HeroParam(playerPartner.heroId, playerPartner.name)),
                    fallbackText = "${playerPartner.name} proposes becoming sworn siblings.",
                ),
                choices = listOf(
                    LocalizedText("social.proposal.accept", fallbackText = "Accept"),
                    LocalizedText("social.proposal.decline", fallbackText = "Decline"),
                ),
            )
            pendingChoices += PendingChoiceContext.Proposal(
                commandId = cmdId,
                kind = ProposalKind.SWORN,
                npcId = playerPartner.heroId,
                npcName = playerPartner.name,
                cityId = cityId,
                cityName = cityId?.value ?: "",
                effectivePoints = effPts,
                totalCompat = totalCompat,
            )
            pendingProposalNpcs += playerPartner.heroId
            working[relationship.pair] = relationship.copy(
                cooldownUntilMonthIndex = currentMonthIndex + BondRules.PLAYER_PROPOSAL_COOLDOWN_MONTHS,
            )
            modifiedPairs += relationship.pair
            return true
        }

        val newMetrics = if (relationship.metrics.total < BondRules.MILESTONE_POINTS) {
            relationship.metrics.copy(
                favor = relationship.metrics.favor + (BondRules.MILESTONE_POINTS - relationship.metrics.total),
            )
        } else {
            relationship.metrics
        }
        val updated = relationship.copy(
            type = HeroRelationType.SWORN_SIBLING,
            metrics = newMetrics,
            lastInteractionDay = gameDay,
        )
        commands += SetRelationCommand(
            commandId = nextCommandId(),
            pair = updated.pair,
            relationType = HeroRelationType.SWORN_SIBLING,
        )
        commands += ShowNotificationCommand(
            commandId = nextCommandId(),
            title = LocalizedText(
                templateKey = "social.sworn.title",
                fallbackText = "Sworn Brotherhood",
            ),
            message = LocalizedText(
                templateKey = "social.sworn.body",
                params = mapOf(
                    "heroA" to HeroParam(heroA.heroId, heroA.name),
                    "heroB" to HeroParam(heroB.heroId, heroB.name),
                ),
                fallbackText = "${heroA.name} and ${heroB.name} became sworn siblings!",
            ),
            importance = NotificationImportance.HIGH,
            subjectHeroId = heroA.heroId,
        )
        memories += MajorEventMemory(
            category = MemoryCategory.MILESTONE,
            content = JournalMessages.sworn(
                first = HeroParam(heroA.heroId, heroA.name),
                second = HeroParam(heroB.heroId, heroB.name),
            ),
            cityId = heroA.cityId ?: heroB.cityId,
            participantIds = listOf(heroA.heroId, heroB.heroId),
        )
        working[relationship.pair] = updated
        modifiedPairs += relationship.pair
        return true
    }

    private companion object {
        const val SWORN_MIN_POINTS = 1000
        const val SWORN_MIN_COMPAT = 16
        const val MIN_SWORN_AGE = 16
    }
}
