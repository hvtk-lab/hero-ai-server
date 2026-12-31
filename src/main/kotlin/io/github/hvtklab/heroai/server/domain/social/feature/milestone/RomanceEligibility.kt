package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.command.NotificationImportance
import io.github.hvtklab.heroai.contract.command.PromptPlayerChoiceCommand
import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.memory.journalDetail
import io.github.hvtklab.heroai.server.domain.social.feature.rivalry.LoveRivalEvaluator
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.JournalMessages
import io.github.hvtklab.heroai.server.domain.social.model.MajorEventMemory
import io.github.hvtklab.heroai.server.domain.social.model.MonthlyRound
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.logging.DiagLog
import kotlin.math.abs
import kotlin.random.Random

internal class RomanceEligibility(
    private val random: Random,
    private val maxAgeGap: Int,
    private val allowPlayerProposals: Boolean = true,
    private val showNpcNotifications: Boolean = true,
) {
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

        val playerPartner = MilestoneEligibility.getPlayerNpcPartner(heroA, heroB, playerHeroId)
        val involvesPlayer = playerPartner != null
        val effPts = MilestoneEligibility.effectivePoints(relationship, heroA, heroB, playerHeroId)

        if (involvesPlayer && !allowPlayerProposals) {
            logBlocked(round, "ROMANCE", "disabled_by_setting", relationship, true, effPts, totalCompat)
            return false
        }

        if (relationship.pair in severedPairs) {
            logBlocked(round, "ROMANCE", "previously_severed", relationship, involvesPlayer, effPts, totalCompat)
            return false
        }

        if ((heroA.age != null && heroA.age!! < MIN_ROMANCE_AGE) ||
            (heroB.age != null && heroB.age!! < MIN_ROMANCE_AGE)
        ) {
            logBlocked(round, "ROMANCE", "underage", relationship, involvesPlayer, effPts, totalCompat)
            return false
        }
        if (heroA.age != null && heroB.age != null && abs(heroA.age!! - heroB.age!!) > maxAgeGap) {
            logBlocked(round, "ROMANCE", "age_gap", relationship, involvesPlayer, effPts, totalCompat)
            return false
        }

        if (!MilestoneEligibility.partnersAvailable(heroA, heroB, playerHeroId, working, heroById.keys)) {
            logBlocked(round, "ROMANCE", "partner_unavailable", relationship, involvesPlayer, effPts, totalCompat)
            return false
        }

        val alreadyLovers = relationship.specialRole == SpecialRelationType.LOVER ||
            relationship.specialRole == SpecialRelationType.BELOVED
        val handler = if (
            alreadyLovers ||
            (effPts >= BondRules.DIRECT_MARRIAGE_MIN_POINTS &&
                MarriageHandler.isEligible(effPts, totalCompat, involvesPlayer))
        ) {
            MarriageHandler
        } else {
            ConfessionHandler
        }
        val isMarriageStep = handler === MarriageHandler
        val milestoneName = if (isMarriageStep) "MARRY" else "CONFESS"
        val actionKind = if (isMarriageStep) ProposalKind.MARRY else ProposalKind.CONFESS
        val familyCheck = ProposalEligibility.check(heroA, heroB, actionKind, relationship.specialRole, familyEvidence)
        if (!familyCheck.isAllowed) {
            logBlocked(
                round, milestoneName, familyCheck.reason, relationship, involvesPlayer, effPts, totalCompat,
                "decision" to familyCheck.decision.name,
                "sources" to familyCheck.sources.joinToString(",") { it.name },
            )
            return false
        }
        val threshold = when {
            isMarriageStep && involvesPlayer -> BondRules.MARRIAGE_PLAYER
            isMarriageStep -> BondRules.MARRIAGE_NPC
            involvesPlayer -> BondRules.CONFESSION_PLAYER
            else -> BondRules.CONFESSION_NPC
        }
        if (!handler.isEligible(effPts, totalCompat, involvesPlayer)) {
            if (effPts >= threshold.minPoints) {
                logBlocked(
                    round, milestoneName, "low_compat", relationship, involvesPlayer, effPts, totalCompat,
                    "minCompat" to threshold.effectiveMinCompat(effPts),
                )
            } else {
                log.debug(
                    DiagLog.line(
                        "milestone_skipped",
                        "milestone" to milestoneName,
                        "reason" to "low_points",
                        "pair" to "${relationship.pair.heroA.value}:${relationship.pair.heroB.value}",
                        "involvesPlayer" to involvesPlayer,
                        "effPts" to effPts,
                        "minPoints" to threshold.minPoints,
                        "totalCompat" to totalCompat,
                    ),
                )
            }
            return false
        }

        if (involvesPlayer) {
            if (playerPartner.heroId in pendingProposalNpcs) {
                logBlocked(round, milestoneName, "proposal_already_pending", relationship, true, effPts, totalCompat)
                return false
            }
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
            val nextCooldown = currentMonthIndex + BondRules.PLAYER_PROPOSAL_COOLDOWN_MONTHS
            working[relationship.pair] = relationship.copy(
                cooldownUntilMonthIndex = nextCooldown,
            )
            modifiedPairs += relationship.pair
            log.info(
                DiagLog.line(
                    "proposal_prompt_queued",
                    "commandId" to cmdId.value,
                    "kind" to kind.name,
                    "npcId" to playerPartner.heroId.value,
                    "npcName" to playerPartner.name,
                    "involvesPlayer" to true,
                    "effPts" to effPts,
                    "totalCompat" to totalCompat,
                    "cooldownUntilMonthIndex" to nextCooldown,
                ),
            )
            return true
        }

        val suitor = if (heroA.gender == HeroGender.MALE) heroA else heroB
        val target = if (heroA.gender == HeroGender.MALE) heroB else heroA
        val charmRatio = (maxOf(20, suitor.stats.charm).toDouble() / maxOf(20, target.stats.charm))
            .coerceIn(0.5, 2.0)

        val chance = handler.chance(effPts, totalCompat, charmRatio)
        if (chance <= 0) {
            logBlocked(
                round, milestoneName, "zero_chance", relationship, false, effPts, totalCompat,
                "chance" to chance,
            )
            return false
        }

        if (allowPlayerProposals) {
            when (LoveRivalEvaluator.intercept(round, suitor, target, relationship, totalCompat, isMarriageStep)) {
                LoveRivalEvaluator.Outcome.PROMPTED -> return true
                LoveRivalEvaluator.Outcome.ALREADY_PENDING -> return false
                LoveRivalEvaluator.Outcome.NO_RIVAL -> Unit
            }
        }

        val roll = random.nextInt(100)
        if (roll >= chance) {
            val nextCooldown = currentMonthIndex + BondRules.REJECTION_COOLDOWN_MONTHS
            working[relationship.pair] = relationship.copy(
                cooldownUntilMonthIndex = nextCooldown,
            )
            modifiedPairs += relationship.pair
            log.info(
                DiagLog.line(
                    "milestone_missed",
                    "milestone" to milestoneName,
                    "outcome" to "missed_roll",
                    "pair" to "${relationship.pair.heroA.value}:${relationship.pair.heroB.value}",
                    "suitorId" to suitor.heroId.value,
                    "targetId" to target.heroId.value,
                    "involvesPlayer" to false,
                    "effPts" to effPts,
                    "totalCompat" to totalCompat,
                    "chance" to chance,
                    "roll" to roll,
                    "cooldownUntilMonthIndex" to nextCooldown,
                ),
            )
            return false
        }

        val completed = handler.complete(
            round, relationship, suitor, target, effPts, totalCompat, chance, showNpcNotifications,
            fromLovers = alreadyLovers,
        )
        working[relationship.pair] = completed
        modifiedPairs += relationship.pair
        log.info(
            DiagLog.line(
                "milestone_completed",
                "milestone" to milestoneName,
                "outcome" to "completed",
                "pair" to "${relationship.pair.heroA.value}:${relationship.pair.heroB.value}",
                "suitorId" to suitor.heroId.value,
                "targetId" to target.heroId.value,
                "involvesPlayer" to false,
                "effPts" to effPts,
                "totalCompat" to totalCompat,
                "chance" to chance,
                "roll" to roll,
                "cooldownUntilMonthIndex" to relationship.cooldownUntilMonthIndex,
            ),
        )
        return true
    }

    private fun logBlocked(
        round: MonthlyRound,
        milestone: String,
        reason: String,
        relationship: Relationship,
        involvesPlayer: Boolean,
        effPts: Int,
        totalCompat: Int,
        vararg extra: Pair<String, Any?>,
    ) {
        round.log.info(
            DiagLog.line(
                "milestone_blocked",
                "milestone" to milestone,
                "reason" to reason,
                "pair" to "${relationship.pair.heroA.value}:${relationship.pair.heroB.value}",
                "involvesPlayer" to involvesPlayer,
                "effPts" to effPts,
                "totalCompat" to totalCompat,
                "cooldownUntilMonthIndex" to relationship.cooldownUntilMonthIndex,
                *extra,
            ),
        )
    }

    private companion object {
        const val MIN_ROMANCE_AGE = 18
    }
}

internal sealed class RomanceHandler(private val nextRole: SpecialRelationType) {
    abstract fun eligible(points: Int, compatibility: Int): Boolean
    abstract fun eligibleForPlayer(points: Int, compatibility: Int): Boolean
    fun isEligible(points: Int, compatibility: Int, involvesPlayer: Boolean): Boolean =
        if (involvesPlayer) eligibleForPlayer(points, compatibility) else eligible(points, compatibility)
    abstract fun chance(points: Int, compatibility: Int, charmRatio: Double): Int
    abstract fun updatedStance(stance: DirectionalStance): DirectionalStance

    fun complete(
        round: MonthlyRound,
        relationship: Relationship,
        suitor: HeroSnapshot,
        target: HeroSnapshot,
        effectivePoints: Int,
        totalCompat: Int,
        chance: Int,
        showNpcNotifications: Boolean = true,
        fromLovers: Boolean = false,
    ): Relationship = with(round) {
        val isMarriage = nextRole == SpecialRelationType.SPOUSE
        val updated = relationship.copy(
            specialRole = nextRole,
            aToB = updatedStance(relationship.aToB),
            bToA = updatedStance(relationship.bToA),
            lastInteractionDay = gameDay,
        )

        commands += SetRelationCommand(
            commandId = nextCommandId(),
            pair = updated.pair,
            relation = nextRole.toBondTypeOrNull() ?: BondType.BELOVED,
        )
        if (showNpcNotifications) {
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
        }
        val cityId = suitor.cityId ?: target.cityId
        memories += MajorEventMemory(
            category = MemoryCategory.ROMANCE,
            content = JournalMessages.npcRomance(
                first = HeroParam(suitor.heroId, suitor.name),
                second = HeroParam(target.heroId, target.name),
                isMarriage = isMarriage,
                fromLovers = fromLovers,
                againstOdds = chance <= BondRules.LOW_CHANCE_JOURNAL_THRESHOLD,
                battleBond = relationship.compatibility.battle >= BondRules.BATTLE_BOND_JOURNAL_MIN_COMPAT,
            ),
            cityId = cityId,
            participantIds = listOf(suitor.heroId, target.heroId),
            primaryReasonCode = if (isMarriage) MemoryReasonCode.MARRIAGE_FORMED else MemoryReasonCode.CONFESSION_FORMED,
            reasonDetails = listOfNotNull(
                journalDetail("POINTS", effectivePoints),
                journalDetail("COMPAT", totalCompat),
                journalDetail("CHANCE", "$chance%"),
                cityId?.let { journalDetail("CITY", it.value) },
            ),
        )
        return updated
    }

}
