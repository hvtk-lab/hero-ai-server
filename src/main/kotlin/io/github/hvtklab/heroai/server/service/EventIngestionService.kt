package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.bridge.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.bridge.command.ServerCommand
import io.github.hvtklab.heroai.contract.bridge.event.BattleEndedEvent
import io.github.hvtklab.heroai.contract.bridge.event.BridgeEventBatchRequest
import io.github.hvtklab.heroai.contract.bridge.event.DayTickEvent
import io.github.hvtklab.heroai.contract.bridge.event.PlayerDecisionEvent
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemorySource
import io.github.hvtklab.heroai.server.domain.memory.ParticipantRole
import io.github.hvtklab.heroai.server.domain.social.PlayerDecisionProcessor
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.friendship.FriendshipStageUpdater
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MonthlyMajorEventsProcessor
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.seeding.HistoricalRelationSeeder
import io.github.hvtklab.heroai.server.domain.social.seeding.nativePlayerBonds
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettingsStore
import io.github.hvtklab.heroai.server.infra.database.dao.BridgeSessionDao
import io.github.hvtklab.heroai.server.infra.database.dao.CampaignDao
import io.github.hvtklab.heroai.server.infra.database.dao.MemoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.PendingChoiceDao
import io.github.hvtklab.heroai.server.infra.database.dao.PendingCommandDao
import io.github.hvtklab.heroai.server.infra.database.dao.RelationshipDao
import io.github.hvtklab.heroai.server.infra.database.entity.CampaignEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryParticipantEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PendingChoiceEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PendingCommandEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
class EventIngestionService(
    private val campaignDao: CampaignDao,
    private val memoryDao: MemoryDao,
    private val relationshipDao: RelationshipDao,
    private val pendingCommandDao: PendingCommandDao,
    private val battleBondProcessor: BattleBondProcessor,
    private val dailySocialProcessor: DailySocialProcessor,
    private val monthlyDecayProcessor: MonthlyDecayProcessor,
    private val transactionRunner: TransactionRunner,
    private val historicalRelationSeeder: HistoricalRelationSeeder = HistoricalRelationSeeder(),
    private val monthlyMajorEventsProcessor: MonthlyMajorEventsProcessor = MonthlyMajorEventsProcessor(),
    private val playerDecisionProcessor: PlayerDecisionProcessor = PlayerDecisionProcessor(),
    private val pendingChoiceDao: PendingChoiceDao? = null,
    private val nextCommandId: () -> CommandId = { CommandId("cmd-${Uuid.generateV7()}") },
    private val bridgeSessionDao: BridgeSessionDao? = null,
    private val socialSettingsStore: SocialSettingsStore? = null,
) {
    /**
     * Ingests a batch of bridge events atomically inside a single database transaction.
     *
     * Complexity: Sum of event handlers (`O(E_battle * (P + U^2 log R) + E_tick * (R log R + Q * M * T))` across the batch).
     */
    suspend fun ingest(request: BridgeEventBatchRequest): EventIngestionResult =
        transactionRunner.inTransaction {
            val session = request.sessionEpoch?.let {
                bridgeSessionDao.requireSession(it, request.campaignKey.value)
            }
            val sequence = request.batchSequence
            if ((session == null) != (sequence == null)) throw BridgeSessionConflict("invalid_batch_sequence")
            if (session != null) {
                if (sequence != null && sequence == session.batchSequence && sequence > 0) {
                    return@inTransaction EventIngestionResult.Accepted(session.processedEvents, session.queuedCommands)
                }
                if (sequence != session.batchSequence + 1) throw BridgeSessionConflict("invalid_batch_sequence")
            }
            var campaign = campaignDao.findByKey(request.campaignKey.value)
                ?: return@inTransaction EventIngestionResult.UnknownCampaign

            val playerHeroId = HeroId(campaign.playerId)
            var queuedInBatch = 0
            var latestRosterJson = session?.latestRosterJson

            for (event in request.events) {
                when (event) {
                    is BattleEndedEvent -> {
                        queuedInBatch += handleBattleEnded(request.campaignKey.value, playerHeroId, event)
                        campaign = advanceTimeline(campaign, event.date)
                    }

                    is DayTickEvent -> {
                        if (session != null && event.heroes.isNotEmpty()) {
                            latestRosterJson = ContractJson.encodeToString(event.heroes.associate { it.heroId.value to it.name })
                        }
                        val (updatedCampaign, queued) = handleDayTick(campaign, playerHeroId, event)
                        campaign = updatedCampaign
                        queuedInBatch += queued
                    }

                    is PlayerDecisionEvent -> {
                        event.date?.let { campaign = advanceTimeline(campaign, it) }
                        queuedInBatch += handlePlayerDecision(campaign, playerHeroId, event)
                    }
                }
            }

            if (session != null && sequence != null) {
                bridgeSessionDao?.upsert(session.copy(
                    batchSequence = sequence,
                    processedEvents = request.events.size,
                    queuedCommands = queuedInBatch,
                    latestRosterJson = latestRosterJson,
                ))
            }
            EventIngestionResult.Accepted(
                processedEvents = request.events.size,
                queuedCommands = queuedInBatch,
            )
        }

    private suspend fun advanceTimeline(campaign: CampaignEntity, date: GameDate): CampaignEntity {
        if (date.gameDay <= campaign.lastSeenGameDay) return campaign
        return campaign.copy(
            lastSeenYear = date.year,
            lastSeenMonth = date.month,
            lastSeenDay = date.day,
            lastSeenGameDay = date.gameDay,
        ).also { campaignDao.upsert(it) }
    }

    /**
     * Persists battle memories and updates `C(U, 2)` relationship snapshots with capped battle compatibility.
     *
     * Complexity: Time `O(P + U^2 * log R)` (indexed SQLite lookup/upsert per unordered pair), Space `O(U^2)`,
     * where `P` = participant list length, `U` = unique participants, and `R` = rows in `relationships`.
     */
    private suspend fun handleBattleEnded(
        campaignKey: String,
        playerHeroId: HeroId,
        event: BattleEndedEvent,
    ): Int {
        val result = battleBondProcessor.process(
            event = event,
            playerHeroId = playerHeroId,
        )
        val gameDay = event.date.gameDay

        val content = result.memoryContent
        if (content != null) {
            insertMemory(
                campaignKey = campaignKey,
                gameDay = gameDay,
                source = MemorySource.GAME_NATIVE,
                category = MemoryCategory.BATTLE,
                cityId = event.cityId?.value,
                content = content,
                participantIds = result.participantIds,
                primaryCandidate = playerHeroId,
            )
        }

        val stageCommands = mutableListOf<ServerCommand>()
        for ((pair, delta) in result.pairDeltas) {
            val existing = relationshipDao.findActivePair(
                campaignKey = campaignKey,
                heroAId = pair.heroA.value,
                heroBId = pair.heroB.value,
            )?.toRelationship(pair) ?: Relationship(pair = pair)

            val updated = FriendshipStageUpdater.updateStage(
                existing.copy(
                    metrics = existing.metrics + delta,
                    compatibility = existing.compatibility.addBattle(result.dynamicCompatDelta),
                    lastInteractionDay = gameDay,
                ),
            )
            FriendshipStageUpdater.transitionCommand(existing, updated, nextCommandId)?.let { stageCommands += it }
            relationshipDao.upsert(updated.toEntity(campaignKey = campaignKey, gameDay = gameDay))
        }

        return enqueueCommands(campaignKey, gameDay, result.commands + stageCommands)
    }

    /**
     * Triggers weekly province social simulation and/or monthly affinity decay when due for the current game date.
     *
     * Complexity:
     * - Social tick due: Time `O(R log R + N + Q * M * (T + 1) + Q * log R)`, Space `O(R + N + Q)`.
     * - Monthly decay due: Time `O(R log R)`, Space `O(R)`.
     * (`R` = relationships in campaign, `N` = heroes, `Q` = social quota, `M` = province peers, `T` = avg traits).
     */
    private suspend fun handleDayTick(
        campaign: CampaignEntity,
        playerHeroId: HeroId,
        event: DayTickEvent,
    ): Pair<CampaignEntity, Int> {
        val gameDay = event.date.gameDay
        val currentMonthIndex = event.date.inWholeMonths
        var nextSocialGameDay = campaign.lastSocialGameDay
        var nextDecayMonthIndex = campaign.lastDecayMonthIndex
        var nextHistoricalSeeded = campaign.historicalSeeded
        var queued = 0

        if (event.heroes.isNotEmpty()) {
            val existing = relationshipDao.findActiveByCampaign(
                campaign.campaignKey,
                participant = if (nextHistoricalSeeded) playerHeroId.value else null,
            ).associate { entity ->
                val pair = HeroPair(HeroId(entity.heroAId), HeroId(entity.heroBId))
                pair to entity.toRelationship(pair)
            }
            val changes = linkedMapOf<HeroPair, Relationship>()
            if (!nextHistoricalSeeded) {
                historicalRelationSeeder.seed(event.heroes, existing, gameDay).associateByTo(changes) { it.pair }
                nextHistoricalSeeded = true
            }
            // Reconcile once before simulation. Later commands on this tick are newer than the snapshot.
            val baseline = if (changes.isEmpty()) existing else existing + changes
            // Bridge may sample the roster before applying a queued change. Never add the delta twice.
            val pendingPairs = pendingCommandDao.findUnacked(campaign.campaignKey).mapNotNullTo(hashSetOf()) {
                (ContractJson.decodeFromString<ServerCommand>(it.payloadJson) as? AdjustRelationMetricsCommand)?.pair
            }
            for (bond in nativePlayerBonds(event.heroes, playerHeroId, baseline)) {
                if (bond.pair !in pendingPairs) changes[bond.pair] = bond
            }
            if (changes.isNotEmpty()) {
                relationshipDao.upsertAll(changes.values.map { it.toEntity(campaign.campaignKey, gameDay) })
            }
        }

        // Keep one immutable configuration across all catch-up rounds and monthly processing.
        val settings = socialSettingsStore?.current()
        val daily = settings?.let(dailySocialProcessor::withSettings) ?: dailySocialProcessor
        val scheduledSocialDays = daily.scheduledGameDays(gameDay, nextSocialGameDay)
        if (scheduledSocialDays.isNotEmpty()) {
            val relationships = relationshipDao.findActiveByCampaign(campaign.campaignKey)
                .associate { entity ->
                    val pair = HeroPair(HeroId(entity.heroAId), HeroId(entity.heroBId))
                    pair to entity.toRelationship(pair)
                }
                .toMutableMap()
            // All rounds use the destination roster. Only the journal and interaction dates are historical.
            val changedPairs = mutableSetOf<HeroPair>()
            for (stepDay in scheduledSocialDays) {
                val outcomes = daily.process(
                    event = event,
                    existingRelationships = relationships,
                    playerHeroId = playerHeroId,
                    overrideGameDay = stepDay,
                )
                for (outcome in outcomes) {
                    relationships[outcome.updated.pair] = outcome.updated
                    changedPairs += outcome.updated.pair
                    insertMemory(
                        campaignKey = campaign.campaignKey,
                        gameDay = stepDay,
                        recordedGameDay = gameDay,
                        source = MemorySource.MOD_SIMULATION,
                        category = outcome.memoryCategory,
                        cityId = outcome.cityId?.value,
                        content = outcome.memoryContent,
                        participantIds = outcome.updated.pair.toList(),
                        primaryCandidate = playerHeroId,
                    )
                    queued += enqueueCommands(campaign.campaignKey, gameDay, outcome.commands)
                }
                nextSocialGameDay = stepDay
            }
            if (changedPairs.isNotEmpty()) {
                relationshipDao.upsertAll(changedPairs.map { pair ->
                    relationships.getValue(pair).toEntity(campaign.campaignKey, gameDay)
                })
            }
        }

        if (currentMonthIndex > nextDecayMonthIndex) {
            val relationshipMap = relationshipDao.findActiveByCampaign(campaign.campaignKey)
                .associate { entity ->
                    val pair = HeroPair(HeroId(entity.heroAId), HeroId(entity.heroBId))
                    pair to entity.toRelationship(pair)
                }
                .toMutableMap()
            val decayProcessor = settings?.let(monthlyDecayProcessor::withSettings) ?: monthlyDecayProcessor
            val decays = decayProcessor.process(
                currentGameDay = gameDay,
                relationships = relationshipMap.values.toList(),
                playerHeroId = playerHeroId,
            )
            val decayCommands = mutableListOf<ServerCommand>()
            for (decay in decays) {
                relationshipDao.upsert(
                    decay.updated.toEntity(
                        campaignKey = campaign.campaignKey,
                        gameDay = gameDay,
                    ),
                )
                relationshipMap[decay.updated.pair] = decay.updated
                decayCommands += decay.commands
            }
            queued += enqueueCommands(campaign.campaignKey, gameDay, decayCommands)

            if (event.heroes.isNotEmpty()) {
                val activeChoices = pendingChoiceDao?.findActiveUnresolved(campaign.campaignKey)
                    ?.map { ContractJson.decodeFromString<PendingChoiceContext>(it.payloadJson) }
                    ?: emptyList()
                val majorProcessor = settings?.let(monthlyMajorEventsProcessor::withSettings) ?: monthlyMajorEventsProcessor
                val majorResult = majorProcessor.process(
                    event = event,
                    existingRelationships = relationshipMap,
                    playerHeroId = playerHeroId,
                    activePendingChoices = activeChoices,
                    playerBondsSynced = true,
                )
                for (updated in majorResult.updatedRelationships) {
                    relationshipDao.upsert(
                        updated.toEntity(
                            campaignKey = campaign.campaignKey,
                            gameDay = gameDay,
                        ),
                    )
                }
                for (memory in majorResult.memories) {
                    insertMemory(
                        campaignKey = campaign.campaignKey,
                        gameDay = gameDay,
                        source = MemorySource.MOD_SIMULATION,
                        category = memory.category,
                        cityId = memory.cityId?.value,
                        content = memory.content,
                        participantIds = memory.participantIds,
                        primaryCandidate = playerHeroId,
                    )
                }
                if (majorResult.pendingChoices.isNotEmpty() && pendingChoiceDao != null) {
                    pendingChoiceDao.upsertAll(
                        majorResult.pendingChoices.map { ctx ->
                            PendingChoiceEntity(
                                campaignKey = campaign.campaignKey,
                                commandId = ctx.commandId.value,
                                gameDay = gameDay,
                                payloadJson = ContractJson.encodeToString(ctx),
                            )
                        },
                    )
                }
                queued += enqueueCommands(campaign.campaignKey, gameDay, majorResult.commands)
            }
            nextDecayMonthIndex = currentMonthIndex
        }

        val nextSeenGameDay = maxOf(campaign.lastSeenGameDay, gameDay)
        val updatedCampaign = if (
            nextSocialGameDay != campaign.lastSocialGameDay ||
            nextDecayMonthIndex != campaign.lastDecayMonthIndex ||
            nextHistoricalSeeded != campaign.historicalSeeded ||
            nextSeenGameDay != campaign.lastSeenGameDay
        ) {
            val saved = campaign.copy(
                lastSeenYear = if (gameDay > campaign.lastSeenGameDay) event.date.year else campaign.lastSeenYear,
                lastSeenMonth = if (gameDay > campaign.lastSeenGameDay) event.date.month else campaign.lastSeenMonth,
                lastSeenDay = if (gameDay > campaign.lastSeenGameDay) event.date.day else campaign.lastSeenDay,
                lastSeenGameDay = nextSeenGameDay,
                lastSocialGameDay = nextSocialGameDay,
                lastDecayMonthIndex = nextDecayMonthIndex,
                historicalSeeded = nextHistoricalSeeded,
            )
            campaignDao.upsert(saved)
            saved
        } else {
            campaign
        }

        return updatedCampaign to queued
    }

    private suspend fun handlePlayerDecision(
        campaign: CampaignEntity,
        playerHeroId: HeroId,
        event: PlayerDecisionEvent,
    ): Int {
        val dao = pendingChoiceDao ?: return 0
        val entity = dao.findUnresolvedByCommandId(
            campaignKey = campaign.campaignKey,
            commandId = event.commandId.value,
        ) ?: return 0

        val context = ContractJson.decodeFromString<PendingChoiceContext>(entity.payloadJson)
        val date = event.date ?: GameDate(
            year = campaign.lastSeenYear,
            month = campaign.lastSeenMonth,
            day = campaign.lastSeenDay,
        )
        val gameDay = date.gameDay
        val monthIndex = date.inWholeMonths

        val relationships = relationshipDao.findActiveByCampaign(campaign.campaignKey)
            .associate { row ->
                val pair = HeroPair(HeroId(row.heroAId), HeroId(row.heroBId))
                pair to row.toRelationship(pair)
            }

        val decisionProcessor = socialSettingsStore?.current()?.let(playerDecisionProcessor::withSettings) ?: playerDecisionProcessor
        val result = decisionProcessor.process(
            context = context,
            choiceIndex = event.choiceIndex,
            playerHeroId = playerHeroId,
            relationships = relationships,
            gameDay = gameDay,
            monthIndex = monthIndex,
        )
        if (!result.resolved) return 0

        for (updated in result.updatedRelationships) {
            relationshipDao.upsert(
                updated.toEntity(
                    campaignKey = campaign.campaignKey,
                    gameDay = gameDay,
                ),
            )
        }
        for (memory in result.memories) {
            insertMemory(
                campaignKey = campaign.campaignKey,
                gameDay = gameDay,
                source = MemorySource.MOD_SIMULATION,
                category = memory.category,
                cityId = memory.cityId?.value,
                content = memory.content,
                participantIds = memory.participantIds,
                primaryCandidate = playerHeroId,
            )
        }
        dao.markResolved(campaign.campaignKey, event.commandId.value, gameDay)
        pendingCommandDao.markAcked(campaign.campaignKey, listOf(event.commandId.value), gameDay)
        return enqueueCommands(campaign.campaignKey, gameDay, result.commands)
    }

    /**
     * Complexity: Time `O(P)`, Space `O(P)` where `P = participantIds.size`.
     */
    private suspend fun insertMemory(
        campaignKey: String,
        gameDay: Int,
        source: MemorySource,
        category: MemoryCategory,
        cityId: String?,
        content: LocalizedText,
        participantIds: List<HeroId>,
        primaryCandidate: HeroId,
        recordedGameDay: Int = gameDay,
    ) {
        val memoryId = memoryDao.insert(
            MemoryEntity(
                campaignKey = campaignKey,
                gameDay = gameDay,
                recordedGameDay = recordedGameDay.takeIf { it != gameDay },
                source = source,
                category = category,
                cityId = cityId,
                content = requireNotNull(content.fallbackText),
                localizedDescriptionJson = ContractJson.encodeToString(content),
            ),
        )
        val hasPrimary = primaryCandidate in participantIds
        val participants = participantIds.mapIndexed { index, heroId ->
            val isPrimary = if (hasPrimary) heroId == primaryCandidate else index == 0
            MemoryParticipantEntity(
                memoryId = memoryId,
                heroId = heroId.value,
                role = if (isPrimary) ParticipantRole.PRIMARY else ParticipantRole.PARTICIPANT,
            )
        }
        memoryDao.insertParticipants(participants)
    }

    /**
     * Complexity: Time `O(C * log K)` (JSON encode + Room batch insert), Space `O(C)` where `C = commands.size`, `K = queued rows`.
     */
    private suspend fun enqueueCommands(
        campaignKey: String,
        gameDay: Int,
        commands: List<ServerCommand>,
    ): Int {
        if (commands.isEmpty()) return 0
        pendingCommandDao.insertAll(
            commands.map { command ->
                PendingCommandEntity(
                    commandId = command.commandId.value,
                    campaignKey = campaignKey,
                    gameDay = gameDay,
                    payloadJson = ContractJson.encodeToString<ServerCommand>(command),
                )
            },
        )
        return commands.size
    }

    private fun RelationshipEntity.toRelationship(pair: HeroPair): Relationship = Relationship(
        pair = pair,
        type = relationType,
        metrics = RelationMetrics(
            favor = favor,
            respect = respect,
            gratitude = gratitude,
            approval = approval,
        ),
        compatibility = DynamicCompatibility(
            battle = battleCompat,
            social = socialCompat,
        ),
        lastInteractionDay = lastInteractionDay,
        cooldownUntilMonthIndex = cooldownUntilMonthIndex,
    )

    private fun Relationship.toEntity(
        campaignKey: String,
        gameDay: Int,
    ): RelationshipEntity = RelationshipEntity(
        campaignKey = campaignKey,
        heroAId = pair.heroA.value,
        heroBId = pair.heroB.value,
        gameDay = gameDay,
        favor = metrics.favor,
        respect = metrics.respect,
        gratitude = metrics.gratitude,
        approval = metrics.approval,
        battleCompat = compatibility.battle,
        socialCompat = compatibility.social,
        relationType = type,
        lastInteractionDay = lastInteractionDay,
        cooldownUntilMonthIndex = cooldownUntilMonthIndex,
        isReverted = false,
    )
}
