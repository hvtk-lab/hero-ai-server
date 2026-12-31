package io.github.hvtklab.heroai.server.domain.social.feature.rivalry

import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.NotificationImportance
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.model.defaultStage
import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.memory.journalDetail
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.ProposalEligibility
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.JournalMessages
import io.github.hvtklab.heroai.server.domain.social.model.MajorEventMemory
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.PlayerDecisionResult
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.logging.DiagLog
import kotlin.random.Random
import org.slf4j.Logger

internal class LoveRivalDecisionHandler(
    private val random: Random,
    private val nextCommandId: () -> CommandId,
    private val log: Logger = DiagLog.social,
) {
    fun resolve(
        context: PendingChoiceContext.LoveRival,
        choiceIndex: Int,
        playerHeroId: HeroId,
        relationships: Map<HeroPair, Relationship>,
        gameDay: Int,
        monthIndex: Int,
        familyEvidence: PreparedFamilyEvidence? = null,
        directBloodRelative: Boolean = false,
    ): PlayerDecisionResult {
        val suitorCrushPair = HeroPair.of(context.suitorId, context.crushId)
        val suitorCrushRel = relationships[suitorCrushPair] ?: Relationship(pair = suitorCrushPair)
        val familyCheck = ProposalEligibility.checkByIds(
            heroAId = context.suitorId,
            heroBId = context.crushId,
            action = if (context.isMarriage) ProposalKind.MARRY else ProposalKind.CONFESS,
            directBloodRelative = directBloodRelative || suitorCrushRel.specialRole?.isBloodRelative == true,
            familyEvidence = familyEvidence,
        )
        if (!familyCheck.isAllowed) {
            log.warn(
                DiagLog.line(
                    "rival_withdrawn",
                    "route" to "reply",
                    "commandId" to context.commandId.value,
                    "choiceIndex" to choiceIndex,
                    "decision" to familyCheck.decision.name,
                    "reason" to familyCheck.reason,
                    "sources" to familyCheck.sources.joinToString(",") { it.name },
                    "suitorId" to context.suitorId.value,
                    "crushId" to context.crushId.value,
                ),
            )
            return PlayerDecisionResult(resolved = true, withdrawn = true)
        }
        val playerSuitorPair = HeroPair.of(playerHeroId, context.suitorId)
        val playerCrushPair = HeroPair.of(playerHeroId, context.crushId)

        val updatedRelationships = mutableListOf<Relationship>()
        val commands = mutableListOf<ServerCommand>()
        val memories = mutableListOf<MajorEventMemory>()

        when (choiceIndex) {
            3 -> {
                updatedRelationships += suitorCrushRel.copy(
                    cooldownUntilMonthIndex = monthIndex + BondRules.REJECTION_COOLDOWN_MONTHS,
                    lastInteractionDay = gameDay,
                )
                commands += ShowNotificationCommand(
                    commandId = nextCommandId(),
                    title = LocalizedText("social.rival.rejected.title", fallbackText = "Proposal Rejected"),
                    message = LocalizedText(
                        templateKey = "social.rival.rejected.body",
                        params = mapOf(
                            "suitor" to HeroParam(context.suitorId, context.suitorName),
                            "crush" to HeroParam(context.crushId, context.crushName),
                        ),
                        fallbackText = "You rejected ${context.suitorName}'s pursuit of ${context.crushName}.",
                    ),
                    importance = NotificationImportance.DEFAULT,
                    subjectHeroId = context.crushId,
                )
                memories += MajorEventMemory(
                    category = MemoryCategory.ROMANCE,
                    content = JournalMessages.rivalRejected(
                        suitor = HeroParam(context.suitorId, context.suitorName),
                        crush = HeroParam(context.crushId, context.crushName),
                    ),
                    cityId = context.cityId,
                    participantIds = listOf(playerHeroId, context.suitorId, context.crushId),
                    primaryReasonCode = MemoryReasonCode.RIVAL_REJECTED,
                    reasonDetails = listOfNotNull(
                        journalDetail("POINTS", context.pairPoints),
                        journalDetail("COMPAT", context.totalCompat),
                        context.cityId?.let { journalDetail("CITY", it.value) },
                    ),
                )
            }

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
                    primaryReasonCode = MemoryReasonCode.RIVAL_BLESSED,
                    reasonDetails = listOfNotNull(
                        journalDetail("POINTS", context.pairPoints),
                        journalDetail("COMPAT", context.totalCompat),
                        journalDetail("STAGE", if (context.isMarriage) "marriage" else "confession"),
                        context.cityId?.let { journalDetail("CITY", it.value) },
                    ),
                )
                log.info(
                    DiagLog.line(
                        "rival_decision",
                        "commandId" to context.commandId.value,
                        "choice" to "bless",
                        "choiceIndex" to choiceIndex,
                        "playerHeroId" to playerHeroId.value,
                        "suitorId" to context.suitorId.value,
                        "suitorName" to context.suitorName,
                        "crushId" to context.crushId.value,
                        "crushName" to context.crushName,
                        "isMarriage" to context.isMarriage,
                        "winner" to "suitor",
                    ),
                )
                log.info(
                    DiagLog.line(
                        "rival_decision",
                        "commandId" to context.commandId.value,
                        "choice" to "bless",
                        "choiceIndex" to choiceIndex,
                        "playerHeroId" to playerHeroId.value,
                        "suitorId" to context.suitorId.value,
                        "suitorName" to context.suitorName,
                        "crushId" to context.crushId.value,
                        "crushName" to context.crushName,
                        "isMarriage" to context.isMarriage,
                        "winner" to "suitor",
                    ),
                )
            }

            1 -> {
                val playerScore = context.playerContestScore + context.playerCrushFavor / 2 + random.nextInt(0, 140)
                val suitorScore = context.suitorContestScore + context.pairPoints / 2 + random.nextInt(0, 130)
                val playerWon = playerScore >= suitorScore
                if (playerWon) {
                    val downgradedRole = if (suitorCrushRel.specialRole == SpecialRelationType.LOVER ||
                        suitorCrushRel.specialRole == SpecialRelationType.BELOVED
                    ) {
                        null
                    } else {
                        suitorCrushRel.specialRole
                    }
                    fun reduceStance(stance: DirectionalStance): DirectionalStance {
                        val reduced = stance.metrics.copy(favor = (stance.metrics.favor - 150).coerceAtLeast(0))
                        val nextStage = if (downgradedRole == null) {
                            FriendshipStages.stageForPoints(reduced.total)
                        } else {
                            stance.stage
                        }
                        return DirectionalStance(metrics = reduced, stage = nextStage)
                    }
                    val updatedPair = FriendshipStages.updateStage(
                        suitorCrushRel.copy(
                            specialRole = downgradedRole,
                            aToB = reduceStance(suitorCrushRel.aToB),
                            bToA = reduceStance(suitorCrushRel.bToA),
                            cooldownUntilMonthIndex = monthIndex + RIVAL_CONTEST_LOSS_COOLDOWN_MONTHS,
                            lastInteractionDay = gameDay,
                        ),
                    )
                    updatedRelationships += updatedPair
                    FriendshipStages.transitionCommand(suitorCrushRel, updatedPair, nextCommandId)?.let {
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
                        primaryReasonCode = MemoryReasonCode.RIVAL_CONTEST_WON,
                        reasonDetails = listOfNotNull(
                            journalDetail("MODE", context.contestMode.name.lowercase()),
                            journalDetail("SCORES", "$playerScore:$suitorScore"),
                            context.cityId?.let { journalDetail("CITY", it.value) },
                        ),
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
                        primaryReasonCode = MemoryReasonCode.RIVAL_CONTEST_LOST,
                        reasonDetails = listOfNotNull(
                            journalDetail("MODE", context.contestMode.name.lowercase()),
                            journalDetail("SCORES", "$playerScore:$suitorScore"),
                            context.cityId?.let { journalDetail("CITY", it.value) },
                        ),
                    )
                }
                log.info(
                    DiagLog.line(
                        "rival_decision",
                        "commandId" to context.commandId.value,
                        "choice" to "contest",
                        "choiceIndex" to choiceIndex,
                        "mode" to context.contestMode.name,
                        "playerScore" to playerScore,
                        "suitorScore" to suitorScore,
                        "winner" to if (playerWon) "player" else "suitor",
                        "playerHeroId" to playerHeroId.value,
                        "suitorId" to context.suitorId.value,
                        "crushId" to context.crushId.value,
                        "isMarriage" to context.isMarriage,
                    ),
                )
            }

            0 -> {
                val playerScore = context.playerCrushFavor + context.playerBaseCompat * 8
                val suitorScore = context.pairPoints + context.totalCompat * 8
                val playerWon = playerScore >= suitorScore
                if (playerWon) {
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
                        primaryReasonCode = MemoryReasonCode.RIVAL_LET_DECIDE,
                        reasonDetails = listOfNotNull(
                            journalDetail("WINNER", "player"),
                            journalDetail("SCORES", "$playerScore:$suitorScore"),
                            context.cityId?.let { journalDetail("CITY", it.value) },
                        ),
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
                        primaryReasonCode = MemoryReasonCode.RIVAL_LET_DECIDE,
                        reasonDetails = listOfNotNull(
                            journalDetail("WINNER", "suitor"),
                            journalDetail("SCORES", "$playerScore:$suitorScore"),
                            context.cityId?.let { journalDetail("CITY", it.value) },
                        ),
                    )
                }
                log.info(
                    DiagLog.line(
                        "rival_decision",
                        "commandId" to context.commandId.value,
                        "choice" to "let_decide",
                        "choiceIndex" to choiceIndex,
                        "playerScore" to playerScore,
                        "suitorScore" to suitorScore,
                        "winner" to if (playerWon) "player" else "suitor",
                        "playerHeroId" to playerHeroId.value,
                        "suitorId" to context.suitorId.value,
                        "crushId" to context.crushId.value,
                        "isMarriage" to context.isMarriage,
                    ),
                )
            }
        }

        return PlayerDecisionResult(
            updatedRelationships = updatedRelationships,
            commands = commands,
            memories = memories,
        )
    }

    private fun applyPlayerDelta(
        relationship: Relationship,
        delta: RelationMetrics,
        gameDay: Int,
        commands: MutableList<ServerCommand>,
    ): Relationship {
        val updated = FriendshipStages.updateStage(
            relationship.withBothStances(metrics = relationship.metrics + delta).copy(
                lastInteractionDay = gameDay,
            ),
        )
        FriendshipStages.transitionCommand(relationship, updated, nextCommandId)?.let { commands += it }
        return updated
    }

    private fun completeSuitorRomance(
        context: PendingChoiceContext.LoveRival,
        suitorCrushRel: Relationship,
        gameDay: Int,
        commands: MutableList<ServerCommand>,
    ): Relationship {
        val nextRole = if (context.isMarriage) SpecialRelationType.SPOUSE else SpecialRelationType.BELOVED
        val nextBond = if (context.isMarriage) BondType.SPOUSE else BondType.BELOVED
        fun updateStance(stance: DirectionalStance): DirectionalStance {
            val metrics = if (context.isMarriage) {
                val deficit = (BondRules.MILESTONE_POINTS - stance.total).coerceAtLeast(0)
                stance.metrics.copy(favor = stance.metrics.favor + deficit)
            } else {
                stance.metrics.copy(favor = stance.metrics.favor + BondRules.CONFESSION_FAVOR_BONUS)
            }
            return DirectionalStance(metrics = metrics, stage = nextRole.defaultStage())
        }
        commands += SetRelationCommand(nextCommandId(), suitorCrushRel.pair, nextBond)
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
            specialRole = nextRole,
            aToB = updateStance(suitorCrushRel.aToB),
            bToA = updateStance(suitorCrushRel.bToA),
            lastInteractionDay = gameDay,
        )
    }

    private companion object {
        const val RIVAL_CONTEST_LOSS_COOLDOWN_MONTHS = 12
        const val RIVAL_DECLINE_COOLDOWN_MONTHS = 9
    }
}
