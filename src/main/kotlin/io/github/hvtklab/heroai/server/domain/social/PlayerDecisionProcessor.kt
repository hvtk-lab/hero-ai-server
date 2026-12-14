package io.github.hvtklab.heroai.server.domain.social

import io.github.hvtklab.heroai.contract.bridge.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.bridge.command.NotificationImportance
import io.github.hvtklab.heroai.contract.bridge.command.ServerCommand
import io.github.hvtklab.heroai.contract.bridge.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.bridge.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.social.feature.friendship.FriendshipStageUpdater
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MonthlyMajorEventsProcessor
import io.github.hvtklab.heroai.server.domain.social.model.JournalMessages
import io.github.hvtklab.heroai.server.domain.social.model.MajorEventMemory
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import kotlin.random.Random
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

data class PlayerDecisionResult(
    val updatedRelationships: List<Relationship> = emptyList(),
    val commands: List<ServerCommand> = emptyList(),
    val memories: List<MajorEventMemory> = emptyList(),
    val resolved: Boolean = true,
)

@OptIn(ExperimentalUuidApi::class)
class PlayerDecisionProcessor(
    private val random: Random = Random.Default,
    private val maxSwornSiblings: Int = MonthlyMajorEventsProcessor.DEFAULT_MAX_SWORN_SIBLINGS,
    private val nextCommandId: () -> CommandId = { CommandId("cmd-${Uuid.generateV7()}") },
    private val settings: SocialSettings? = null,
) {
    internal fun withSettings(snapshot: SocialSettings) =
        PlayerDecisionProcessor(random, maxSwornSiblings, nextCommandId, snapshot)

    fun process(
        context: PendingChoiceContext,
        choiceIndex: Int,
        playerHeroId: HeroId,
        relationships: Map<HeroPair, Relationship>,
        gameDay: Int,
        monthIndex: Int,
    ): PlayerDecisionResult = when (context) {
        is PendingChoiceContext.Proposal -> {
            if (choiceIndex !in 0..1) {
                PlayerDecisionResult(resolved = false)
            } else {
                resolveProposal(
                    context = context,
                    accepted = choiceIndex == 0,
                    playerHeroId = playerHeroId,
                    relationships = relationships,
                    gameDay = gameDay,
                    monthIndex = monthIndex,
                )
            }
        }

        is PendingChoiceContext.LoveRival -> {
            if (choiceIndex !in 0..2) {
                PlayerDecisionResult(resolved = false)
            } else {
                resolveLoveRival(
                    context = context,
                    choiceIndex = choiceIndex,
                    playerHeroId = playerHeroId,
                    relationships = relationships,
                    gameDay = gameDay,
                    monthIndex = monthIndex,
                )
            }
        }
    }

    private fun resolveProposal(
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
            val declined = existing.copy(
                cooldownUntilMonthIndex = monthIndex + MonthlyMajorEventsProcessor.PLAYER_PROPOSAL_COOLDOWN_MONTHS,
            )
            val category = if (context.kind == ProposalKind.SWORN) MemoryCategory.MILESTONE else MemoryCategory.ROMANCE
            memories += MajorEventMemory(
                category = category,
                content = JournalMessages.proposal(
                    hero = HeroParam(context.npcId, context.npcName),
                    kind = context.kind,
                    accepted = false,
                ),
                cityId = context.cityId,
                participantIds = listOf(playerHeroId, context.npcId),
            )
            return PlayerDecisionResult(
                updatedRelationships = listOf(declined),
                memories = memories,
            )
        }

        val (nextType, favorBonus, category) = when (context.kind) {
            ProposalKind.SWORN -> Triple(HeroRelationType.SWORN_SIBLING, SWORN_ACCEPT_FAVOR, MemoryCategory.MILESTONE)
            ProposalKind.MARRY -> Triple(HeroRelationType.SPOUSE, MARRY_ACCEPT_FAVOR, MemoryCategory.ROMANCE)
            ProposalKind.CONFESS -> Triple(HeroRelationType.LOVER, CONFESS_ACCEPT_FAVOR, MemoryCategory.ROMANCE)
        }

        if (!isProposalStillValid(context.kind, existing, playerHeroId, context.npcId, relationships)) {
            return PlayerDecisionResult()
        }

        val basePoints = maxOf(existing.metrics.total, context.effectivePoints)
        val currentDeficit = basePoints - existing.metrics.total
        val minMilestone = if (nextType == HeroRelationType.SWORN_SIBLING || nextType == HeroRelationType.SPOUSE) {
            MonthlyMajorEventsProcessor.SWORN_MILESTONE_POINTS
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
        memories += MajorEventMemory(
            category = category,
            content = JournalMessages.proposal(
                hero = HeroParam(context.npcId, context.npcName),
                kind = context.kind,
                accepted = true,
            ),
            cityId = context.cityId,
            participantIds = listOf(playerHeroId, context.npcId),
        )

        return PlayerDecisionResult(
            updatedRelationships = listOf(updated),
            commands = commands,
            memories = memories,
        )
    }

    private fun resolveLoveRival(
        context: PendingChoiceContext.LoveRival,
        choiceIndex: Int,
        playerHeroId: HeroId,
        relationships: Map<HeroPair, Relationship>,
        gameDay: Int,
        monthIndex: Int,
    ): PlayerDecisionResult {
        val suitorCrushPair = HeroPair.of(context.suitorId, context.crushId)
        val suitorCrushRel = relationships[suitorCrushPair] ?: Relationship(pair = suitorCrushPair)
        val playerSuitorPair = HeroPair.of(playerHeroId, context.suitorId)
        val playerCrushPair = HeroPair.of(playerHeroId, context.crushId)

        val updatedRelationships = mutableListOf<Relationship>()
        val commands = mutableListOf<ServerCommand>()
        val memories = mutableListOf<MajorEventMemory>()

        when (choiceIndex) {
            2 -> {
                val suitorDelta = RelationMetrics(favor = 100, respect = 50)
                val crushDelta = RelationMetrics(favor = 60, respect = 30)
                updatedRelationships += applyPlayerDelta(
                    relationships[playerSuitorPair] ?: Relationship(pair = playerSuitorPair),
                    suitorDelta,
                    gameDay,
                    commands,
                )
                updatedRelationships += applyPlayerDelta(
                    relationships[playerCrushPair] ?: Relationship(pair = playerCrushPair),
                    crushDelta,
                    gameDay,
                    commands,
                )
                commands += AdjustRelationMetricsCommand(nextCommandId(), playerSuitorPair, suitorDelta)
                commands += AdjustRelationMetricsCommand(nextCommandId(), playerCrushPair, crushDelta)
                updatedRelationships += completeSuitorRomance(context, suitorCrushRel, gameDay, commands)
                memories += MajorEventMemory(
                    category = MemoryCategory.ROMANCE,
                    content = JournalMessages.bless(
                        suitor = HeroParam(context.suitorId, context.suitorName),
                        crush = HeroParam(context.crushId, context.crushName),
                    ),
                    cityId = context.cityId,
                    participantIds = listOf(playerHeroId, context.suitorId, context.crushId),
                )
            }

            1 -> {
                val playerScore = context.playerContestScore + context.playerCrushFavor / 2 + random.nextInt(0, 140)
                val suitorScore = context.suitorContestScore + context.pairPoints / 2 + random.nextInt(0, 130)
                if (playerScore >= suitorScore) {
                    val downgradedType = if (suitorCrushRel.type == HeroRelationType.LOVER) {
                        HeroRelationType.CLOSE_FRIEND
                    } else {
                        suitorCrushRel.type
                    }
                    val reducedFavor = (suitorCrushRel.metrics.favor - 150).coerceAtLeast(0)
                    val updatedPair = FriendshipStageUpdater.updateStage(
                        suitorCrushRel.copy(
                            type = downgradedType,
                            metrics = suitorCrushRel.metrics.copy(favor = reducedFavor),
                            cooldownUntilMonthIndex = monthIndex + RIVAL_CONTEST_LOSS_COOLDOWN_MONTHS,
                            lastInteractionDay = gameDay,
                        ),
                    )
                    updatedRelationships += updatedPair
                    FriendshipStageUpdater.transitionCommand(suitorCrushRel, updatedPair, nextCommandId)?.let {
                        commands += it
                    }
                    val crushDelta = RelationMetrics(favor = 80, respect = 40)
                    updatedRelationships += applyPlayerDelta(
                        relationships[playerCrushPair] ?: Relationship(pair = playerCrushPair),
                        crushDelta,
                        gameDay,
                        commands,
                    )
                    commands += AdjustRelationMetricsCommand(nextCommandId(), playerCrushPair, crushDelta)
                    commands += ShowNotificationCommand(
                        commandId = nextCommandId(),
                        title = LocalizedText("social.rival.won.title", fallbackText = "Rival Defeated"),
                        message = LocalizedText(
                            templateKey = "social.rival.won.body",
                            params = mapOf(
                                "suitor" to HeroParam(context.suitorId, context.suitorName),
                                "crush" to HeroParam(context.crushId, context.crushName),
                            ),
                            fallbackText = "You defeated ${context.suitorName} in ${context.contestModeLabel}; ${context.crushName} chose you!",
                        ),
                        importance = NotificationImportance.HIGH,
                        subjectHeroId = context.crushId,
                    )
                    memories += MajorEventMemory(
                        category = MemoryCategory.ROMANCE,
                        content = JournalMessages.rivalContest(
                            suitor = HeroParam(context.suitorId, context.suitorName),
                            crush = HeroParam(context.crushId, context.crushName),
                            mode = context.contestMode,
                            modeLabel = context.contestModeLabel,
                            playerScore = playerScore,
                            rivalScore = suitorScore,
                            playerWon = true,
                        ),
                        cityId = context.cityId,
                        participantIds = listOf(playerHeroId, context.suitorId, context.crushId),
                    )
                } else {
                    updatedRelationships += completeSuitorRomance(context, suitorCrushRel, gameDay, commands)
                    memories += MajorEventMemory(
                        category = MemoryCategory.ROMANCE,
                        content = JournalMessages.rivalContest(
                            suitor = HeroParam(context.suitorId, context.suitorName),
                            crush = HeroParam(context.crushId, context.crushName),
                            mode = context.contestMode,
                            modeLabel = context.contestModeLabel,
                            playerScore = playerScore,
                            rivalScore = suitorScore,
                            playerWon = false,
                        ),
                        cityId = context.cityId,
                        participantIds = listOf(playerHeroId, context.suitorId, context.crushId),
                    )
                }
            }

            else -> {
                val playerScore = context.playerCrushFavor + context.playerBaseCompat * 8
                val suitorScore = context.pairPoints + context.totalCompat * 8
                if (playerScore >= suitorScore) {
                    updatedRelationships += suitorCrushRel.copy(
                        cooldownUntilMonthIndex = monthIndex + RIVAL_DECLINE_COOLDOWN_MONTHS,
                        lastInteractionDay = gameDay,
                    )
                    val crushDelta = RelationMetrics(favor = 50, respect = 25)
                    updatedRelationships += applyPlayerDelta(
                        relationships[playerCrushPair] ?: Relationship(pair = playerCrushPair),
                        crushDelta,
                        gameDay,
                        commands,
                    )
                    commands += AdjustRelationMetricsCommand(nextCommandId(), playerCrushPair, crushDelta)
                    memories += MajorEventMemory(
                        category = MemoryCategory.ROMANCE,
                        content = JournalMessages.rivalDeclined(
                            suitor = HeroParam(context.suitorId, context.suitorName),
                            crush = HeroParam(context.crushId, context.crushName),
                        ),
                        cityId = context.cityId,
                        participantIds = listOf(playerHeroId, context.suitorId, context.crushId),
                    )
                } else {
                    updatedRelationships += completeSuitorRomance(context, suitorCrushRel, gameDay, commands)
                    memories += MajorEventMemory(
                        category = MemoryCategory.ROMANCE,
                        content = JournalMessages.rivalChosen(
                            suitor = HeroParam(context.suitorId, context.suitorName),
                            crush = HeroParam(context.crushId, context.crushName),
                        ),
                        cityId = context.cityId,
                        participantIds = listOf(playerHeroId, context.suitorId, context.crushId),
                    )
                }
            }
        }

        return PlayerDecisionResult(
            updatedRelationships = updatedRelationships,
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
            if (existing.type == HeroRelationType.SWORN_SIBLING) return false
            val maxSworn = (settings?.maxSwornSiblings ?: maxSwornSiblings)
                .coerceIn(SocialSettings.MIN_SWORN_SIBLINGS, SocialSettings.MAX_SWORN_SIBLINGS)
            val npcSwornCount = countSwornSiblings(npcId, relationships)
            npcSwornCount < maxSworn
        }

        ProposalKind.CONFESS -> {
            if (existing.type == HeroRelationType.LOVER || existing.type == HeroRelationType.SPOUSE) return false
            !npcHasOtherRomancePartner(npcId, playerHeroId, relationships)
        }

        ProposalKind.MARRY -> {
            if (existing.type == HeroRelationType.SPOUSE) return false
            !npcHasOtherRomancePartner(npcId, playerHeroId, relationships)
        }
    }

    private fun countSwornSiblings(
        heroId: HeroId,
        relationships: Map<HeroPair, Relationship>,
    ): Int = relationships.values.count { rel ->
        rel.type == HeroRelationType.SWORN_SIBLING &&
            (rel.pair.heroA == heroId || rel.pair.heroB == heroId)
    }

    private fun npcHasOtherRomancePartner(
        npcId: HeroId,
        playerHeroId: HeroId,
        relationships: Map<HeroPair, Relationship>,
    ): Boolean = relationships.values.any { rel ->
        (rel.type == HeroRelationType.LOVER || rel.type == HeroRelationType.SPOUSE) &&
            ((rel.pair.heroA == npcId && rel.pair.heroB != playerHeroId) ||
                (rel.pair.heroB == npcId && rel.pair.heroA != playerHeroId))
    }

    private fun applyPlayerDelta(
        relationship: Relationship,
        delta: RelationMetrics,
        gameDay: Int,
        commands: MutableList<ServerCommand>,
    ): Relationship {
        val updated = FriendshipStageUpdater.updateStage(
            relationship.copy(
                metrics = relationship.metrics + delta,
                lastInteractionDay = gameDay,
            ),
        )
        FriendshipStageUpdater.transitionCommand(relationship, updated, nextCommandId)?.let { commands += it }
        return updated
    }

    private fun completeSuitorRomance(
        context: PendingChoiceContext.LoveRival,
        suitorCrushRel: Relationship,
        gameDay: Int,
        commands: MutableList<ServerCommand>,
    ): Relationship {
        val nextType = if (context.isMarriage) HeroRelationType.SPOUSE else HeroRelationType.LOVER
        val updatedMetrics = if (context.isMarriage) {
            val deficit = MonthlyMajorEventsProcessor.SWORN_MILESTONE_POINTS - suitorCrushRel.metrics.total
            if (deficit > 0) suitorCrushRel.metrics.copy(favor = suitorCrushRel.metrics.favor + deficit) else suitorCrushRel.metrics
        } else {
            suitorCrushRel.metrics.copy(favor = suitorCrushRel.metrics.favor + MonthlyMajorEventsProcessor.CONFESSION_FAVOR_BONUS)
        }
        commands += SetRelationCommand(nextCommandId(), suitorCrushRel.pair, nextType)
        commands += ShowNotificationCommand(
            commandId = nextCommandId(),
            title = LocalizedText(
                templateKey = if (context.isMarriage) "social.marriage.title" else "social.confession.title",
                fallbackText = if (context.isMarriage) "Marriage" else "New Lovers",
            ),
            message = LocalizedText(
                templateKey = if (context.isMarriage) "social.marriage.body" else "social.confession.body",
                params = mapOf(
                    "suitor" to HeroParam(context.suitorId, context.suitorName),
                    "target" to HeroParam(context.crushId, context.crushName),
                ),
                fallbackText = "${context.suitorName} and ${context.crushName} became ${if (context.isMarriage) "spouses" else "lovers"}.",
            ),
            importance = NotificationImportance.HIGH,
            subjectHeroId = context.crushId,
        )
        return suitorCrushRel.copy(
            type = nextType,
            metrics = updatedMetrics,
            lastInteractionDay = gameDay,
        )
    }

    companion object {
        const val SWORN_ACCEPT_FAVOR = 100
        const val MARRY_ACCEPT_FAVOR = 120
        const val CONFESS_ACCEPT_FAVOR = 80
        const val RIVAL_CONTEST_LOSS_COOLDOWN_MONTHS = 12
        const val RIVAL_DECLINE_COOLDOWN_MONTHS = 9
    }
}
