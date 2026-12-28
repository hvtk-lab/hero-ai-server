package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.command.NotificationImportance
import io.github.hvtklab.heroai.contract.command.PromptPlayerChoiceCommand
import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.model.defaultStage
import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.memory.journalDetail
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.JournalMessages
import io.github.hvtklab.heroai.server.domain.social.model.MajorEventMemory
import io.github.hvtklab.heroai.server.domain.social.model.MonthlyRound
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import io.github.hvtklab.heroai.server.logging.DiagLog
import kotlin.math.roundToInt
import kotlin.random.Random

internal class SwornBrotherhoodHandler(
    private val random: Random,
    private val maxSwornSiblings: Int,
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
        val effPts = MilestoneEligibility.effectivePoints(relationship, heroA, heroB, playerHeroId)
        val playerPartner = MilestoneEligibility.getPlayerNpcPartner(heroA, heroB, playerHeroId)
        val involvesPlayer = playerPartner != null
        if (MilestoneEligibility.areBloodRelatives(heroA, heroB, relationship.specialRole, relationship, playerHeroId, kinshipGraph)) {
            log.debug(
                DiagLog.line(
                    "milestone_skipped",
                    "milestone" to "SWORN",
                    "reason" to "blood_relative",
                    "pair" to "${relationship.pair.heroA.value}:${relationship.pair.heroB.value}",
                ),
            )
            return false
        }
        if (relationship.specialRole == SpecialRelationType.BELOVED ||
            relationship.specialRole == SpecialRelationType.LOVER ||
            relationship.specialRole == SpecialRelationType.SPOUSE ||
            MilestoneEligibility.isNativeLover(heroA, heroB, playerHeroId) ||
            MilestoneEligibility.areAlreadyNativeSwornOrSpouse(heroA, heroB, playerHeroId)
        ) {
            log.debug(
                DiagLog.line(
                    "milestone_skipped",
                    "milestone" to "SWORN",
                    "reason" to "already_romantic_partner",
                    "pair" to "${relationship.pair.heroA.value}:${relationship.pair.heroB.value}",
                ),
            )
            return false
        }
        if (involvesPlayer && !allowPlayerProposals) {
            logBlocked(round, "disabled_by_setting", relationship, true, effPts, totalCompat)
            return false
        }
        if (relationship.pair in severedPairs) {
            logBlocked(round, "previously_severed", relationship, involvesPlayer, effPts, totalCompat)
            return false
        }
        if (involvesPlayer &&
            (playerPartner.heroId in markedCrushes || playerPartner.isPlayerCrush)
        ) {
            log.debug(
                DiagLog.line(
                    "milestone_skipped",
                    "milestone" to "SWORN",
                    "reason" to "player_marked_crush",
                    "pair" to "${relationship.pair.heroA.value}:${relationship.pair.heroB.value}",
                ),
            )
            return false
        }

        val threshold = if (involvesPlayer) BondRules.SWORN_PLAYER else BondRules.SWORN_NPC
        if (!threshold.isMet(effPts, totalCompat)) {
            if (effPts >= threshold.minPoints) {
                logBlocked(
                    round, "low_compat", relationship, involvesPlayer, effPts, totalCompat,
                    "minCompat" to threshold.effectiveMinCompat(effPts),
                )
            } else {
                log.debug(
                    DiagLog.line(
                        "milestone_skipped",
                        "milestone" to "SWORN",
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

        if ((heroA.age != null && heroA.age!! < MIN_SWORN_AGE) ||
            (heroB.age != null && heroB.age!! < MIN_SWORN_AGE)
        ) {
            logBlocked(round, "underage", relationship, involvesPlayer, effPts, totalCompat)
            return false
        }

        val maxSworn = maxSwornSiblings
            .coerceIn(SocialSettings.MIN_SWORN_SIBLINGS, SocialSettings.MAX_SWORN_SIBLINGS)

        if (!MilestoneEligibility.hasSwornSlot(heroA, working, playerHeroId, maxSworn) ||
            !MilestoneEligibility.hasSwornSlot(heroB, working, playerHeroId, maxSworn)
        ) {
            logBlocked(
                round, "max_sworn", relationship, involvesPlayer, effPts, totalCompat,
                "maxSworn" to maxSworn,
            )
            return false
        }

        if (involvesPlayer) {
            if (playerPartner.heroId in pendingProposalNpcs) {
                logBlocked(round, "proposal_already_pending", relationship, true, effPts, totalCompat)
                return false
            }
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
            val nextCooldown = currentMonthIndex + BondRules.PLAYER_PROPOSAL_COOLDOWN_MONTHS
            working[relationship.pair] = relationship.copy(
                cooldownUntilMonthIndex = nextCooldown,
            )
            modifiedPairs += relationship.pair
            log.info(
                DiagLog.line(
                    "proposal_prompt_queued",
                    "commandId" to cmdId.value,
                    "kind" to ProposalKind.SWORN.name,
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

        val prob = 100.0 * (effPts + totalCompat * 6.0 - 1000.0) / 300.0
        val chance = prob.roundToInt().coerceIn(0, 100)
        if (chance <= 0) {
            logBlocked(
                round, "zero_chance", relationship, false, effPts, totalCompat,
                "chance" to chance,
            )
            return false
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
                    "milestone" to "SWORN",
                    "outcome" to "missed_roll",
                    "pair" to "${relationship.pair.heroA.value}:${relationship.pair.heroB.value}",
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

        fun floorSworn(stance: DirectionalStance): DirectionalStance {
            val deficit = (BondRules.MILESTONE_POINTS - stance.total).coerceAtLeast(0)
            return DirectionalStance(
                metrics = stance.metrics.copy(favor = stance.metrics.favor + deficit),
                stage = SpecialRelationType.SWORN_BOND.defaultStage(),
            )
        }
        val updated = relationship.copy(
            specialRole = SpecialRelationType.SWORN_BOND,
            aToB = floorSworn(relationship.aToB),
            bToA = floorSworn(relationship.bToA),
            lastInteractionDay = gameDay,
        )
        commands += SetRelationCommand(
            commandId = nextCommandId(),
            pair = updated.pair,
            relation = BondType.SWORN_BOND,
        )
        if (showNpcNotifications) {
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
        }
        val sharedWine = heroA.traits.any { it.trim().equals("likewine", ignoreCase = true) } &&
            heroB.traits.any { it.trim().equals("likewine", ignoreCase = true) }
        val cityId = heroA.cityId ?: heroB.cityId
        memories += MajorEventMemory(
            category = MemoryCategory.MILESTONE,
            content = JournalMessages.sworn(
                first = HeroParam(heroA.heroId, heroA.name),
                second = HeroParam(heroB.heroId, heroB.name),
                againstOdds = chance <= BondRules.LOW_CHANCE_JOURNAL_THRESHOLD,
                battleBond = relationship.compatibility.battle >= BondRules.BATTLE_BOND_JOURNAL_MIN_COMPAT,
                sharedWine = sharedWine,
            ),
            cityId = cityId,
            participantIds = listOf(heroA.heroId, heroB.heroId),
            primaryReasonCode = MemoryReasonCode.SWORN_FORMED,
            reasonDetails = listOfNotNull(
                journalDetail("POINTS", effPts),
                journalDetail("COMPAT", totalCompat),
                journalDetail("CHANCE", "$chance%"),
                cityId?.let { journalDetail("CITY", it.value) },
            ),
        )
        working[relationship.pair] = updated
        modifiedPairs += relationship.pair
        log.info(
            DiagLog.line(
                "milestone_completed",
                "milestone" to "SWORN",
                "outcome" to "completed",
                "pair" to "${relationship.pair.heroA.value}:${relationship.pair.heroB.value}",
                "heroAId" to heroA.heroId.value,
                "heroBId" to heroB.heroId.value,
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
                "milestone" to "SWORN",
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
        const val MIN_SWORN_AGE = 16
    }
}
