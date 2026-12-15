package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.bridge.command.NotificationImportance
import io.github.hvtklab.heroai.contract.bridge.command.PromptPlayerChoiceCommand
import io.github.hvtklab.heroai.contract.bridge.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.bridge.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.common.HeroGender
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.social.feature.rivalry.LoveRivalEvaluator
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.JournalMessages
import io.github.hvtklab.heroai.server.domain.social.model.MajorEventMemory
import io.github.hvtklab.heroai.server.domain.social.model.MonthlyRound
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.math.abs
import kotlin.random.Random

internal class RomanceEligibility(private val random: Random, private val maxAgeGap: Int) {
    fun tryResolve(
        round: MonthlyRound,
        relationship: Relationship,
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        totalCompat: Int,
    ): Boolean = with(round) {
        if (heroA.gender == HeroGender.UNKNOWN ||
            heroB.gender == HeroGender.UNKNOWN ||
            heroA.gender == heroB.gender
        ) {
            return false
        }

        if ((heroA.age != null && heroA.age!! < MIN_ROMANCE_AGE) ||
            (heroB.age != null && heroB.age!! < MIN_ROMANCE_AGE)
        ) {
            return false
        }
        if (heroA.age != null && heroB.age != null && abs(heroA.age!! - heroB.age!!) > maxAgeGap) {
            return false
        }

        val playerPartner = MilestoneEligibility.getPlayerNpcPartner(heroA, heroB, playerHeroId)
        val involvesPlayer = playerPartner != null
        val effPts = MilestoneEligibility.effectivePoints(relationship, heroA, heroB, playerHeroId)

        if (!MilestoneEligibility.partnersAvailable(heroA, heroB, playerHeroId, working)) return false

        val handler = if (
            relationship.type == HeroRelationType.LOVER ||
            MarriageHandler.isEligible(effPts, totalCompat, involvesPlayer)
        ) {
            MarriageHandler
        } else {
            ConfessionHandler
        }
        if (!handler.isEligible(effPts, totalCompat, involvesPlayer)) return false
        val isMarriageStep = handler === MarriageHandler

        if (involvesPlayer) {
            if (playerPartner.heroId in pendingProposalNpcs) return false
            val kind = if (isMarriageStep) ProposalKind.MARRY else ProposalKind.CONFESS
            val cmdId = nextCommandId()
            val cityId = playerPartner.cityId
            commands += PromptPlayerChoiceCommand(
                commandId = cmdId,
                title = LocalizedText(
                    templateKey = if (isMarriageStep) "social.proposal.marry.title" else "social.proposal.confess.title",
                    params = mapOf("hero" to HeroParam(playerPartner.heroId, playerPartner.name)),
                    fallbackText = if (isMarriageStep) "Marriage Proposal from ${playerPartner.name}" else "Confession from ${playerPartner.name}",
                ),
                description = LocalizedText(
                    templateKey = if (isMarriageStep) "social.proposal.marry.body" else "social.proposal.confess.body",
                    params = mapOf("hero" to HeroParam(playerPartner.heroId, playerPartner.name)),
                    fallbackText = "${playerPartner.name} wishes to ${if (isMarriageStep) "marry you" else "become lovers"}.",
                ),
                choices = listOf(
                    LocalizedText("social.proposal.accept", fallbackText = "Accept"),
                    LocalizedText("social.proposal.decline", fallbackText = "Decline"),
                ),
            )
            pendingChoices += PendingChoiceContext.Proposal(
                commandId = cmdId,
                kind = kind,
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

        val suitor = if (heroA.gender == HeroGender.MALE) heroA else heroB
        val target = if (heroA.gender == HeroGender.MALE) heroB else heroA
        val charmRatio = (maxOf(20, suitor.stats.charm).toDouble() / maxOf(20, target.stats.charm))
            .coerceIn(0.5, 2.0)

        val chance = handler.chance(effPts, totalCompat, charmRatio)
        if (chance <= 0) return false

        when (LoveRivalEvaluator.intercept(round, suitor, target, relationship, totalCompat, isMarriageStep)) {
            LoveRivalEvaluator.Outcome.PROMPTED -> return true
            LoveRivalEvaluator.Outcome.ALREADY_PENDING -> return false
            LoveRivalEvaluator.Outcome.NO_RIVAL -> Unit
        }

        if (random.nextInt(100) >= chance) {
            working[relationship.pair] = relationship.copy(
                cooldownUntilMonthIndex = currentMonthIndex + BondRules.REJECTION_COOLDOWN_MONTHS,
            )
            modifiedPairs += relationship.pair
            return false
        }

        val completed = handler.complete(round, relationship, suitor, target)
        working[relationship.pair] = completed
        modifiedPairs += relationship.pair
        return true
    }

    private companion object {
        const val MIN_ROMANCE_AGE = 18
    }
}

internal sealed class RomanceHandler(private val nextType: HeroRelationType) {
    abstract fun eligible(points: Int, compatibility: Int): Boolean
    abstract fun eligibleForPlayer(points: Int, compatibility: Int): Boolean
    fun isEligible(points: Int, compatibility: Int, involvesPlayer: Boolean): Boolean =
        if (involvesPlayer) eligibleForPlayer(points, compatibility) else eligible(points, compatibility)
    abstract fun chance(points: Int, compatibility: Int, charmRatio: Double): Int
    abstract fun metrics(relationship: Relationship): RelationMetrics

    fun complete(
        round: MonthlyRound,
        relationship: Relationship,
        suitor: HeroSnapshot,
        target: HeroSnapshot,
    ): Relationship = with(round) {
        val isMarriage = nextType == HeroRelationType.SPOUSE
        val updated = relationship.copy(type = nextType, metrics = metrics(relationship), lastInteractionDay = gameDay)

        commands += SetRelationCommand(
            commandId = nextCommandId(),
            pair = updated.pair,
            relationType = nextType,
        )
        commands += ShowNotificationCommand(
            commandId = nextCommandId(),
            title = LocalizedText(
                templateKey = if (isMarriage) "social.marriage.title" else "social.confession.title",
                fallbackText = if (isMarriage) "Marriage" else "New Lovers",
            ),
            message = LocalizedText(
                templateKey = if (isMarriage) "social.marriage.body" else "social.confession.body",
                params = mapOf(
                    "suitor" to HeroParam(suitor.heroId, suitor.name),
                    "target" to HeroParam(target.heroId, target.name),
                ),
                fallbackText = if (isMarriage) {
                    "${suitor.name} and ${target.name} got married!"
                } else {
                    "${suitor.name} confessed to ${target.name} and they became lovers!"
                },
            ),
            importance = NotificationImportance.HIGH,
            subjectHeroId = target.heroId,
        )
        memories += MajorEventMemory(
            category = MemoryCategory.ROMANCE,
            content = JournalMessages.npcRomance(
                first = HeroParam(suitor.heroId, suitor.name),
                second = HeroParam(target.heroId, target.name),
                isMarriage = isMarriage,
            ),
            cityId = suitor.cityId ?: target.cityId,
            participantIds = listOf(suitor.heroId, target.heroId),
        )
        return updated
    }

}
