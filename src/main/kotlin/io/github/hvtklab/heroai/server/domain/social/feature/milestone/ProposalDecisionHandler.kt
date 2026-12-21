package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.NotificationImportance
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationType
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.memory.journalDetail
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.JournalMessages
import io.github.hvtklab.heroai.server.domain.social.model.MajorEventMemory
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.PlayerDecisionResult
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import io.github.hvtklab.heroai.server.logging.DiagLog
import org.slf4j.Logger

internal class ProposalDecisionHandler(
    private val maxSwornSiblings: Int,
    private val nextCommandId: () -> CommandId,
    private val log: Logger = DiagLog.social,
) {
    fun resolve(
        context: PendingChoiceContext.Proposal,
        accepted: Boolean,
        playerHeroId: HeroId,
        relationships: Map<HeroPair, Relationship>,
        gameDay: Int,
        monthIndex: Int,
    ): PlayerDecisionResult {
        val pair = HeroPair.of(playerHeroId, context.npcId)
        val existing = relationships[pair] ?: Relationship(pair = pair)
        val commands = mutableListOf<ServerCommand>()
        val memories = mutableListOf<MajorEventMemory>()

        if (!accepted) {
            val nextCooldown = monthIndex + BondRules.PLAYER_PROPOSAL_COOLDOWN_MONTHS
            val declined = existing.copy(
                cooldownUntilMonthIndex = nextCooldown,
            )
            val category = if (context.kind == ProposalKind.SWORN) MemoryCategory.MILESTONE else MemoryCategory.ROMANCE
            val reasonCode = when (context.kind) {
                ProposalKind.SWORN -> MemoryReasonCode.SWORN_DECLINED
                ProposalKind.CONFESS -> MemoryReasonCode.CONFESSION_DECLINED
                ProposalKind.MARRY -> MemoryReasonCode.MARRIAGE_DECLINED
            }
            memories += MajorEventMemory(
                category = category,
                content = JournalMessages.proposal(
                    hero = HeroParam(context.npcId, context.npcName),
                    kind = context.kind,
                    accepted = false,
                ),
                cityId = context.cityId,
                participantIds = listOf(playerHeroId, context.npcId),
                primaryReasonCode = reasonCode,
                reasonDetails = listOfNotNull(
                    journalDetail("POINTS", context.effectivePoints),
                    journalDetail("COMPAT", context.totalCompat),
                    context.cityId?.let { journalDetail("CITY", it.value) },
                ),
            )
            log.info(
                DiagLog.line(
                    "proposal_decision",
                    "commandId" to context.commandId.value,
                    "kind" to context.kind.name,
                    "decision" to "decline",
                    "playerHeroId" to playerHeroId.value,
                    "npcId" to context.npcId.value,
                    "npcName" to context.npcName,
                    "cooldownUntilMonthIndex" to nextCooldown,
                ),
            )
            log.info(
                DiagLog.line(
                    "proposal_decision",
                    "commandId" to context.commandId.value,
                    "kind" to context.kind.name,
                    "decision" to "decline",
                    "playerHeroId" to playerHeroId.value,
                    "npcId" to context.npcId.value,
                    "npcName" to context.npcName,
                    "cooldownUntilMonthIndex" to nextCooldown,
                ),
            )
            return PlayerDecisionResult(
                updatedRelationships = listOf(declined),
                memories = memories,
            )
        }

        val (nextType, favorBonus, category) = when (context.kind) {
            ProposalKind.SWORN -> Triple(RelationType.SWORN_BOND, SWORN_ACCEPT_FAVOR, MemoryCategory.MILESTONE)
            ProposalKind.MARRY -> Triple(RelationType.SPOUSE, MARRY_ACCEPT_FAVOR, MemoryCategory.ROMANCE)
            ProposalKind.CONFESS -> Triple(RelationType.LOVER, CONFESS_ACCEPT_FAVOR, MemoryCategory.ROMANCE)
        }

        if (!isProposalStillValid(context.kind, existing, playerHeroId, context.npcId, relationships)) {
            log.warn(
                DiagLog.line(
                    "proposal_decision_stale",
                    "commandId" to context.commandId.value,
                    "kind" to context.kind.name,
                    "playerHeroId" to playerHeroId.value,
                    "npcId" to context.npcId.value,
                    "npcName" to context.npcName,
                    "existingType" to existing.type.name,
                ),
            )
            return PlayerDecisionResult()
        }

        val basePoints = maxOf(existing.metrics.total, context.effectivePoints)
        val currentDeficit = basePoints - existing.metrics.total
        val minMilestone = if (nextType == RelationType.SWORN_BOND || nextType == RelationType.SPOUSE) {
            BondRules.MILESTONE_POINTS
        } else {
            0
        }
        val extraForMilestone = (minMilestone - (existing.metrics.total + currentDeficit + favorBonus)).coerceAtLeast(0)
        val updatedMetrics = existing.metrics.copy(
            favor = existing.metrics.favor + currentDeficit + favorBonus + extraForMilestone,
        )
        val updated = existing.copy(
            type = nextType,
            metrics = updatedMetrics,
            lastInteractionDay = gameDay,
        )

        commands += AdjustRelationMetricsCommand(
            commandId = nextCommandId(),
            pair = pair,
            delta = RelationMetrics(favor = favorBonus),
        )
        commands += SetRelationCommand(
            commandId = nextCommandId(),
            pair = pair,
            relationType = nextType,
        )
        commands += ShowNotificationCommand(
            commandId = nextCommandId(),
            title = LocalizedText(
                templateKey = "social.proposal.accepted.title",
                fallbackText = when (context.kind) {
                    ProposalKind.SWORN -> "Sworn Brotherhood"
                    ProposalKind.MARRY -> "Marriage"
                    ProposalKind.CONFESS -> "New Lovers"
                },
            ),
            message = LocalizedText(
                templateKey = "social.proposal.accepted.body",
                params = mapOf("hero" to HeroParam(context.npcId, context.npcName)),
                fallbackText = "You and ${context.npcName} formed a bond (${nextType.name}).",
            ),
            importance = NotificationImportance.HIGH,
            subjectHeroId = context.npcId,
        )
        val reasonCode = when (context.kind) {
            ProposalKind.SWORN -> MemoryReasonCode.SWORN_ACCEPTED
            ProposalKind.CONFESS -> MemoryReasonCode.CONFESSION_ACCEPTED
            ProposalKind.MARRY -> MemoryReasonCode.MARRIAGE_ACCEPTED
        }
        memories += MajorEventMemory(
            category = category,
            content = JournalMessages.proposal(
                hero = HeroParam(context.npcId, context.npcName),
                kind = context.kind,
                accepted = true,
            ),
            cityId = context.cityId,
            participantIds = listOf(playerHeroId, context.npcId),
            primaryReasonCode = reasonCode,
            reasonDetails = listOfNotNull(
                journalDetail("POINTS", updatedMetrics.total),
                journalDetail("COMPAT", context.totalCompat),
                context.cityId?.let { journalDetail("CITY", it.value) },
            ),
        )

        log.info(
            DiagLog.line(
                "proposal_decision",
                "commandId" to context.commandId.value,
                "kind" to context.kind.name,
                "decision" to "accept",
                "playerHeroId" to playerHeroId.value,
                "npcId" to context.npcId.value,
                "npcName" to context.npcName,
                "nextType" to nextType.name,
                "favorTotal" to updatedMetrics.total,
            ),
        )

        log.info(
            DiagLog.line(
                "proposal_decision",
                "commandId" to context.commandId.value,
                "kind" to context.kind.name,
                "decision" to "accept",
                "playerHeroId" to playerHeroId.value,
                "npcId" to context.npcId.value,
                "npcName" to context.npcName,
                "nextType" to nextType.name,
                "favorTotal" to updatedMetrics.total,
            ),
        )

        return PlayerDecisionResult(
            updatedRelationships = listOf(updated),
            commands = commands,
            memories = memories,
        )
    }

    private fun isProposalStillValid(
        kind: ProposalKind,
        existing: Relationship,
        playerHeroId: HeroId,
        npcId: HeroId,
        relationships: Map<HeroPair, Relationship>,
    ): Boolean = when (kind) {
        ProposalKind.SWORN -> {
            if (existing.type == RelationType.SWORN_BOND ||
                existing.type == RelationType.LOVER ||
                existing.type == RelationType.SPOUSE
            ) return false
            val maxSworn = maxSwornSiblings
                .coerceIn(SocialSettings.MIN_SWORN_SIBLINGS, SocialSettings.MAX_SWORN_SIBLINGS)
            val npcSwornCount = countSwornSiblings(npcId, relationships)
            npcSwornCount < maxSworn
        }

        ProposalKind.CONFESS -> {
            if (existing.type == RelationType.SWORN_BOND ||
                existing.type == RelationType.LOVER ||
                existing.type == RelationType.SPOUSE
            ) return false
            !npcHasOtherRomancePartner(npcId, playerHeroId, relationships)
        }

        ProposalKind.MARRY -> {
            if (existing.type == RelationType.SWORN_BOND ||
                existing.type == RelationType.SPOUSE
            ) return false
            !npcHasOtherRomancePartner(npcId, playerHeroId, relationships)
        }
    }

    private fun countSwornSiblings(
        heroId: HeroId,
        relationships: Map<HeroPair, Relationship>,
    ): Int = relationships.values.count { rel ->
        rel.type == RelationType.SWORN_BOND &&
            (rel.pair.heroA == heroId || rel.pair.heroB == heroId)
    }

    private fun npcHasOtherRomancePartner(
        npcId: HeroId,
        playerHeroId: HeroId,
        relationships: Map<HeroPair, Relationship>,
    ): Boolean = relationships.values.any { rel ->
        (rel.type == RelationType.LOVER || rel.type == RelationType.SPOUSE) &&
            ((rel.pair.heroA == npcId && rel.pair.heroB != playerHeroId) ||
                (rel.pair.heroB == npcId && rel.pair.heroA != playerHeroId))
    }

    private companion object {
        const val SWORN_ACCEPT_FAVOR = 100
        const val MARRY_ACCEPT_FAVOR = 120
        const val CONFESS_ACCEPT_FAVOR = 80
    }
}
