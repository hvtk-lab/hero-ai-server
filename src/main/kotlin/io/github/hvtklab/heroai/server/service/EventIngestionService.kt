package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.event.BattleEndedEvent
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.event.PlayerDecisionEvent
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.social.journal.SocialReasonDto
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.memory.MemorySource
import io.github.hvtklab.heroai.server.domain.memory.ParticipantRole
import io.github.hvtklab.heroai.server.domain.social.PlayerDecisionProcessor
import io.github.hvtklab.heroai.server.domain.social.SocialChange
import io.github.hvtklab.heroai.server.domain.social.SocialClock
import io.github.hvtklab.heroai.server.domain.social.SocialDayTickCoordinator
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.friendship.FriendshipStageUpdater
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MonthlyMajorEventsProcessor
import io.github.hvtklab.heroai.server.domain.social.model.DirectedKinshipEdge
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.model.KinshipGraph
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationStatus
import io.github.hvtklab.heroai.server.domain.social.seeding.HistoricalRelationSeeder
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettingsStore
import io.github.hvtklab.heroai.server.infra.database.dao.BridgeSessionDao
import io.github.hvtklab.heroai.server.infra.database.dao.CampaignDao
import io.github.hvtklab.heroai.server.infra.database.dao.MemoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.NativeOutgoingBaselineDao
import io.github.hvtklab.heroai.server.infra.database.dao.PendingChoiceDao
import io.github.hvtklab.heroai.server.infra.database.dao.PendingCommandDao
import io.github.hvtklab.heroai.server.infra.database.dao.PlayerCrushDao
import io.github.hvtklab.heroai.server.infra.database.dao.RelationshipDao
import io.github.hvtklab.heroai.server.infra.database.dao.SpecialRelationDao
import io.github.hvtklab.heroai.server.infra.database.entity.CampaignEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryParticipantEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PendingChoiceEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PendingCommandEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.logging.DiagLog
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import org.slf4j.Logger
import org.slf4j.LoggerFactory

internal data class DayTickLatency(
    val campaignKey: String,
    val gameDay: Int,
    val heroCount: Int,
    val bondCount: Int,
    val changeCount: Int,
    val queuedCommands: Int,
    val loadMs: Long,
    val evalMs: Long,
    val persistMs: Long,
    val totalMs: Long,
) {
    fun formatSlowLog(): String =
        "Slow DayTick ingestion: campaign=$campaignKey day=$gameDay heroes=$heroCount bonds=$bondCount " +
            "changes=$changeCount queued=$queuedCommands totalMs=$totalMs " +
            "(loadMs=$loadMs, evalMs=$evalMs, persistMs=$persistMs)"
}

@OptIn(ExperimentalUuidApi::class)
class EventIngestionService(
    private val campaignDao: CampaignDao,
    private val memoryDao: MemoryDao,
    private val relationshipDao: RelationshipDao,
    private val pendingCommandDao: PendingCommandDao,
    private val battleBondProcessor: BattleBondProcessor,
    dailySocialProcessor: DailySocialProcessor,
    monthlyDecayProcessor: MonthlyDecayProcessor,
    private val transactionRunner: TransactionRunner,
    historicalRelationSeeder: HistoricalRelationSeeder = HistoricalRelationSeeder(),
    monthlyMajorEventsProcessor: MonthlyMajorEventsProcessor = MonthlyMajorEventsProcessor(),
    private val playerDecisionProcessor: PlayerDecisionProcessor = PlayerDecisionProcessor(),
    private val pendingChoiceDao: PendingChoiceDao? = null,
    private val nextCommandId: () -> CommandId = { CommandId("cmd-${Uuid.generateV7()}") },
    private val bridgeSessionDao: BridgeSessionDao? = null,
    private val socialSettingsStore: SocialSettingsStore? = null,
    private val playerCrushDao: PlayerCrushDao? = null,
    private val specialRelationDao: SpecialRelationDao? = null,
    private val nativeOutgoingBaselineDao: NativeOutgoingBaselineDao? = null,
    private val nanoTime: () -> Long = System::nanoTime,
    private val slowThresholdMs: Long = SLOW_THRESHOLD_MS,
    private val slowLog: (String) -> Unit = { logger.warn(it) },
    private val log: Logger = DiagLog.bridge,
) {
    internal companion object {
        const val SLOW_THRESHOLD_MS = 500L
        private val logger = LoggerFactory.getLogger(EventIngestionService::class.java)
        private fun nanosToMs(nanos: Long): Long = (nanos / 1_000_000L).coerceAtLeast(0L)
    }

    private data class DayTickOutcome(
        val campaign: CampaignEntity,
        val queuedCommands: Int,
        val loggedSlow: Boolean,
    )

    private val socialDays = SocialDayTickCoordinator(
        historicalRelationSeeder, dailySocialProcessor, monthlyDecayProcessor, monthlyMajorEventsProcessor,
    )

    /**
     * Ingests a batch of bridge events atomically inside a single database transaction.
     *
     * Complexity: Sum of event handlers (`O(E_battle * (P + U^2 log R) + E_tick * (R log R + Q * M * T))` across the batch).
     */
    suspend fun ingest(request: BridgeSendEventsRequest): EventIngestionResult {
        val batchStartNs = nanoTime()
        var loggedSlowDayTick = false
        var queuedInBatch = 0
        val audits = mutableListOf<String>()
        val result = transactionRunner.inTransaction {
            val session = request.sessionEpoch?.let {
                bridgeSessionDao.requireSession(it, request.campaignKey.value, log)
            }
            val sequence = request.batchSequence
            if ((session == null) != (sequence == null)) {
                log.warn(
                    DiagLog.line(
                        "event_batch_conflict",
                        "reason" to "invalid_batch_sequence",
                        "campaignKey" to request.campaignKey.value,
                        "sessionEpoch" to request.sessionEpoch,
                        "batchSequence" to sequence,
                        "activeEpoch" to session?.epoch,
                    ),
                )
                throw BridgeSessionConflict("invalid_batch_sequence")
            }
            if (session != null) {
                if (sequence != null && sequence == session.batchSequence && sequence > 0) {
                    log.info(
                        DiagLog.line(
                            "event_batch_duplicate",
                            "campaignKey" to request.campaignKey.value,
                            "sessionEpoch" to session.epoch,
                            "batchSequence" to sequence,
                            "processedEvents" to session.processedEvents,
                            "queuedCommands" to session.queuedCommands,
                        ),
                    )
                    return@inTransaction EventIngestionResult.Accepted(session.processedEvents, session.queuedCommands)
                }
                if (sequence != session.batchSequence + 1) {
                    log.warn(
                        DiagLog.line(
                            "event_batch_conflict",
                            "reason" to "invalid_batch_sequence",
                            "campaignKey" to request.campaignKey.value,
                            "sessionEpoch" to session.epoch,
                            "expectedSequence" to session.batchSequence + 1,
                            "receivedSequence" to sequence,
                        ),
                    )
                    throw BridgeSessionConflict("invalid_batch_sequence")
                }
            }
            var campaign = campaignDao.findByKey(request.campaignKey.value) ?: run {
                log.warn(
                    DiagLog.line(
                        "event_batch_rejected",
                        "reason" to "unknown_campaign",
                        "campaignKey" to request.campaignKey.value,
                        "sessionEpoch" to request.sessionEpoch,
                        "batchSequence" to request.batchSequence,
                        "eventCount" to request.events.size,
                    ),
                )
                return@inTransaction EventIngestionResult.UnknownCampaign
            }

            val playerHeroId = HeroId(campaign.playerId)
            var latestRosterJson = session?.latestRosterJson
            var latestClansJson = session?.latestClansJson

            for (event in request.events) {
                when (event) {
                    is BattleEndedEvent -> {
                        queuedInBatch += handleBattleEnded(request.campaignKey.value, playerHeroId, event, latestRosterJson)
                        campaign = advanceTimeline(campaign, event.date)
                    }

                    is DayTickEvent -> {
                        if (session != null && event.heroes.isNotEmpty()) {
                            latestRosterJson = ContractJson.encodeToString(event.heroes.associate { it.heroId.value to it.name })
                            val clanMap = event.heroes.mapNotNull { h ->
                                h.clanIds?.takeIf { it.isNotEmpty() }?.let { h.heroId.value to it }
                            }.toMap()
                            if (clanMap.isNotEmpty()) {
                                latestClansJson = ContractJson.encodeToString(clanMap)
                            }
                        }
                        val legacyTick = event.auditNativeSocial(playerHeroId) { audits.add(it) }
                        val outcome = handleDayTick(campaign, playerHeroId, legacyTick, event, latestClansJson, audits)
                        campaign = outcome.campaign
                        queuedInBatch += outcome.queuedCommands
                        loggedSlowDayTick = loggedSlowDayTick || outcome.loggedSlow
                    }

                    is PlayerDecisionEvent -> {
                        event.date?.let { campaign = advanceTimeline(campaign, it) }
                        queuedInBatch += handlePlayerDecision(campaign, playerHeroId, event, latestClansJson)
                    }
                }
            }

            if (session != null && sequence != null) {
                bridgeSessionDao?.upsert(session.copy(
                    batchSequence = sequence,
                    processedEvents = request.events.size,
                    queuedCommands = queuedInBatch,
                    latestRosterJson = latestRosterJson,
                    latestClansJson = latestClansJson,
                ))
            }
            EventIngestionResult.Accepted(
                processedEvents = request.events.size,
                queuedCommands = queuedInBatch,
            )
        }
        for (summary in audits) log.info("{} sessionEpoch={} batchSequence={}", summary, request.sessionEpoch, request.batchSequence)
        val batchTotalMs = nanosToMs(nanoTime() - batchStartNs)
        if (batchTotalMs >= slowThresholdMs && !loggedSlowDayTick) {
            slowLog(
                "Slow event batch ingestion: campaign=${request.campaignKey.value} " +
                    "events=${request.events.size} queued=$queuedInBatch totalMs=$batchTotalMs",
            )
        }
        return result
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
        latestRosterJson: String? = null,
    ): Int {
        val rosterJson = latestRosterJson
            ?: bridgeSessionDao?.active()?.takeIf { it.campaignKey == campaignKey }?.latestRosterJson
        val heroNames = rosterJson
            ?.let { ContractJson.decodeFromString<Map<String, String>>(it) }
            .orEmpty()
        val result = battleBondProcessor.process(
            event = event,
            playerHeroId = playerHeroId,
            heroNames = heroNames,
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
                primaryReasonCode = result.primaryReasonCode,
                reasonDetails = result.reasonDetails,
            )
        }

        val stageCommands = mutableListOf<ServerCommand>()
        for ((pair, delta) in result.pairDeltas) {
            val existing = relationshipDao.findActivePair(
                campaignKey = campaignKey,
                heroAId = pair.heroA.value,
                heroBId = pair.heroB.value,
            )?.toRelationship(pair) ?: Relationship(pair = pair)

            val compatDelta = result.pairCompatDeltas[pair] ?: result.dynamicCompatDelta
            val updated = FriendshipStageUpdater.afterBattle(existing, delta, compatDelta, gameDay)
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
        rawEvent: DayTickEvent,
        latestClansJson: String?,
        audits: MutableList<String>,
    ): DayTickOutcome {
        val tickStartNs = nanoTime()
        val gameDay = event.date.gameDay
        val clock = SocialClock(campaign.lastSocialGameDay, campaign.lastDecayMonthIndex, campaign.historicalSeeded)
        val tick = socialDays.plan(event, clock, socialSettingsStore?.current())
        val key = campaign.campaignKey
        val loadAllBonds = tick.needsAllBonds || (tick.hasRoster && nativeOutgoingBaselineDao != null)
        val existing = if (loadAllBonds || tick.hasRoster) {
            relationshipDao.findActiveByCampaign(key, participant = if (loadAllBonds) null else playerHeroId.value)
                .associate { entity ->
                    val pair = HeroPair(HeroId(entity.heroAId), HeroId(entity.heroBId))
                    pair to entity.toRelationship(pair)
                }
        } else emptyMap()
        val unackedEntities = if (tick.hasRoster) {
            pendingCommandDao.findUnacked(key)
        } else emptyList()
        val unackedCommands = unackedEntities.mapNotNull { decodeStoredCommand(it.payloadJson) }
        val pendingMetricPairs = unackedCommands.mapNotNullTo(hashSetOf()) {
            (it as? AdjustRelationMetricsCommand)?.pair
        }
        val pendingBondPairs = unackedCommands.mapNotNullTo(hashSetOf()) {
            when (it) {
                is SetRelationCommand -> it.pair
                is RevokeRelationCommand -> it.pair
                else -> null
            }
        }
        val freshPendingBondPairs = unackedEntities.mapNotNullTo(hashSetOf()) { entity ->
            if (gameDay - entity.gameDay <= 1) {
                (decodeStoredCommand(entity.payloadJson) as? SetRelationCommand)?.pair
            } else {
                null
            }
        }
        val activeChoices = if (tick.needsChoices && pendingChoiceDao != null) {
            pendingChoiceDao.findActiveUnresolved(key).map { ContractJson.decodeFromString<PendingChoiceContext>(it.payloadJson) }
        } else emptyList()
        val markedCrushes = if ((tick.needsChoices || tick.hasRoster) && playerCrushDao != null) {
            playerCrushDao.findHeroIdsByCampaign(key).mapTo(hashSetOf(), ::HeroId)
        } else emptySet()
        val existingSpecialRows = if (tick.hasRoster && specialRelationDao != null) {
            specialRelationDao.findAllByCampaign(key)
        } else emptyList()
        val existingBaselines = if (tick.hasRoster && nativeOutgoingBaselineDao != null) {
            nativeOutgoingBaselineDao.findActiveByCampaign(key)
        } else emptyList()
        val afterLoadNs = nanoTime()
        if (DiagLog.bridge.isDebugEnabled && (loadAllBonds || tick.hasRoster)) {
            rawEvent.reconcileNativeSocialShadow(
                playerId = playerHeroId,
                existing = existing,
                includesNpcPairs = loadAllBonds,
                report = { audits.add(it) },
            )
        }

        val persistedClans = decodeClansMap(latestClansJson)
        val initialKinshipEdges = existingSpecialRows.toKinshipEdges()
        val preReconcileKinshipGraph = if (tick.hasRoster) {
            KinshipGraph.build(
                heroes = rawEvent.heroes,
                persistedEdges = initialKinshipEdges,
                relationships = existing.values,
                persistedClans = persistedClans,
            )
        } else {
            KinshipGraph.EMPTY
        }

        val specialDiff = if (tick.hasRoster && specialRelationDao != null) {
            SpecialRelationReconciler.reconcile(
                campaignKey = key,
                playerHeroId = playerHeroId,
                gameDay = gameDay,
                heroes = rawEvent.heroes,
                existingRows = existingSpecialRows,
                pendingBondPairs = pendingBondPairs,
                deceasedHeroIds = rawEvent.deceasedHeroIds,
                kinshipGraph = preReconcileKinshipGraph,
            ).also { diff ->
                applySpecialRelationDiff(diff)
                for (memory in diff.memories) {
                    insertMemory(
                        campaignKey = key,
                        gameDay = gameDay,
                        source = MemorySource.GAME_NATIVE,
                        category = memory.category,
                        cityId = memory.cityId?.value,
                        content = memory.content,
                        participantIds = memory.participantIds,
                        primaryCandidate = playerHeroId,
                        primaryReasonCode = memory.primaryReasonCode,
                        reasonDetails = memory.reasonDetails,
                    )
                }
            }
        } else {
            SpecialRelationSyncDiff()
        }
        val severedPairs = if (tick.hasRoster && specialRelationDao != null) {
            SpecialRelationReconciler.severedPairs(existingSpecialRows, specialDiff)
        } else {
            emptySet()
        }

        val workingExisting = if (tick.hasRoster && nativeOutgoingBaselineDao != null) {
            val outgoingDiff = NativeOutgoingReconciler.reconcile(
                campaignKey = key,
                playerHeroId = playerHeroId,
                gameDay = gameDay,
                heroes = rawEvent.heroes,
                deceasedHeroIds = rawEvent.deceasedHeroIds,
                existingRelationships = existing,
                existingBaselines = existingBaselines,
                freshPendingBondPairs = freshPendingBondPairs,
            )
            if (outgoingDiff.updatedRelationships.isNotEmpty()) {
                relationshipDao.upsertAll(outgoingDiff.updatedRelationships.map { it.toEntity(key, gameDay) })
            }
            if (outgoingDiff.updatedBaselines.isNotEmpty()) {
                nativeOutgoingBaselineDao.upsertAll(outgoingDiff.updatedBaselines)
            }
            for (memory in outgoingDiff.memories) {
                insertMemory(
                    campaignKey = key,
                    gameDay = gameDay,
                    source = MemorySource.GAME_NATIVE,
                    category = memory.category,
                    cityId = memory.cityId?.value,
                    content = memory.content,
                    participantIds = memory.participantIds,
                    primaryCandidate = playerHeroId,
                    primaryReasonCode = memory.primaryReasonCode,
                    reasonDetails = memory.reasonDetails,
                )
            }
            outgoingDiff.summaryLine(gameDay)?.let { audits.add(it) }
            if (outgoingDiff.updatedRelationships.isEmpty()) {
                existing
            } else {
                existing + outgoingDiff.updatedRelationships.associateBy { it.pair }
            }
        } else {
            existing
        }

        val effectiveSpecialRows = if (tick.hasRoster && specialRelationDao != null) {
            val endedIds = specialDiff.endings.mapTo(hashSetOf()) { it.id }
            existingSpecialRows.filter { !it.isReverted && it.id !in endedIds } + specialDiff.inserts
        } else {
            existingSpecialRows.filter { !it.isReverted }
        }
        val persistedKinshipEdges = (existingSpecialRows + specialDiff.inserts).toKinshipEdges()
        val kinshipGraph = if (tick.hasRoster) {
            KinshipGraph.build(
                heroes = rawEvent.heroes,
                persistedEdges = persistedKinshipEdges,
                relationships = workingExisting.values,
                persistedClans = persistedClans,
            )
        } else {
            KinshipGraph.EMPTY
        }

        val kinshipReconcileDiff = if (tick.hasRoster) {
            KinshipBondReconciler.reconcile(
                gameDay = gameDay,
                heroes = rawEvent.heroes,
                relationships = workingExisting,
                activeSpecialRows = effectiveSpecialRows,
                kinshipGraph = kinshipGraph,
                pendingBondPairs = pendingBondPairs,
                nextCommandId = nextCommandId,
            )
        } else {
            KinshipReconcileDiff()
        }
        var queuedFromKinshipReconcile = 0
        val reconciledExisting = if (!kinshipReconcileDiff.isEmpty) {
            if (kinshipReconcileDiff.endings.isNotEmpty() && specialRelationDao != null) {
                for (ending in kinshipReconcileDiff.endings) {
                    specialRelationDao.markEnded(ending.id, ending.endReason, ending.endedDay)
                }
            }
            if (kinshipReconcileDiff.updatedRelationships.isNotEmpty()) {
                relationshipDao.upsertAll(kinshipReconcileDiff.updatedRelationships.map { it.toEntity(key, gameDay) })
            }
            if (kinshipReconcileDiff.commands.isNotEmpty()) {
                queuedFromKinshipReconcile = enqueueCommands(key, gameDay, kinshipReconcileDiff.commands)
            }
            audits.addAll(kinshipReconcileDiff.auditLines)
            if (kinshipReconcileDiff.updatedRelationships.isEmpty()) {
                workingExisting
            } else {
                workingExisting + kinshipReconcileDiff.updatedRelationships.associateBy { it.pair }
            }
        } else {
            workingExisting
        }

        // Remove any stale player crush marks once a hero has a blood, kin/clan, or active special relation with the player.
        val effectiveCrushes = if (tick.hasRoster && playerCrushDao != null && markedCrushes.isNotEmpty()) {
            val playerSpecialPartners = buildSet {
                for (rel in reconciledExisting.values) {
                    if ((rel.specialRole != null || rel.isBloodRelative) &&
                        (rel.pair.heroA == playerHeroId || rel.pair.heroB == playerHeroId)
                    ) {
                        add(if (rel.pair.heroA == playerHeroId) rel.pair.heroB else rel.pair.heroA)
                    }
                }
                if (specialRelationDao != null) {
                    val kinshipEndedIds = kinshipReconcileDiff.endings.mapTo(hashSetOf()) { it.id }
                    for (row in effectiveSpecialRows) {
                        if (row.id in kinshipEndedIds) continue
                        if (row.ownerId == playerHeroId.value &&
                            (row.status == SpecialRelationStatus.ACTIVE || row.role.isBloodRelative)
                        ) {
                            add(HeroId(row.partnerId))
                        }
                    }
                }
            }
            val cleared = markedCrushes.filter { crushId ->
                crushId in playerSpecialPartners || kinshipGraph.areKinOrSameClan(playerHeroId, crushId)
            }
            if (cleared.isNotEmpty()) {
                for (crushId in cleared) {
                    playerCrushDao.delete(key, crushId.value)
                }
                audits.add(
                    DiagLog.line(
                        "player_crush_reconcile",
                        "gameDay" to gameDay,
                        "clearedCount" to cleared.size,
                        "clearedHeroIds" to cleared.joinToString(",") { it.value },
                    ),
                )
                markedCrushes - cleared.toSet()
            } else {
                markedCrushes
            }
        } else {
            markedCrushes
        }

        val diff = tick.process(
            player = playerHeroId,
            existing = reconciledExisting,
            pendingMetricPairs = pendingMetricPairs,
            activeChoices = activeChoices,
            markedCrushes = effectiveCrushes,
            pendingBondPairs = pendingBondPairs,
            severedPairs = severedPairs,
            persistedKinshipEdges = persistedKinshipEdges,
            persistedClans = persistedClans,
        )
        val afterEvalNs = nanoTime()
        val queued = queuedFromKinshipReconcile + persistSocialChanges(key, playerHeroId, gameDay, diff.changes)
        val nextSocialGameDay = diff.nextSocialGameDay
        val nextDecayMonthIndex = diff.nextDecayMonthIndex
        val nextHistoricalSeeded = diff.historicalSeeded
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
        val endNs = nanoTime()
        val totalMs = nanosToMs(endNs - tickStartNs)
        val loggedSlow = if (totalMs >= slowThresholdMs) {
            slowLog(
                DayTickLatency(
                    campaignKey = key,
                    gameDay = gameDay,
                    heroCount = event.heroes.size,
                    bondCount = existing.size,
                    changeCount = diff.changes.size,
                    queuedCommands = queued,
                    loadMs = nanosToMs(afterLoadNs - tickStartNs),
                    evalMs = nanosToMs(afterEvalNs - afterLoadNs),
                    persistMs = nanosToMs(endNs - afterEvalNs),
                    totalMs = totalMs,
                ).formatSlowLog(),
            )
            true
        } else {
            false
        }

        return DayTickOutcome(updatedCampaign, queued, loggedSlow)
    }

    private suspend fun persistSocialChanges(
        key: String,
        player: HeroId,
        day: Int,
        changes: List<SocialChange>,
    ): Int {
        var queued = 0
        for (change in changes) {
            when (change) {
                is SocialChange.Bonds -> relationshipDao.upsertAll(change.updatedRelationships.map { it.toEntity(key, day) })
                is SocialChange.Journal -> insertMemory(
                    campaignKey = key,
                    gameDay = change.day,
                    recordedGameDay = day,
                    source = MemorySource.MOD_SIMULATION,
                    category = change.memory.category,
                    cityId = change.memory.cityId?.value,
                    content = change.memory.content,
                    participantIds = change.memory.participantIds,
                    primaryCandidate = player,
                    primaryReasonCode = change.memory.primaryReasonCode,
                    reasonDetails = change.memory.reasonDetails,
                )
                is SocialChange.Choices -> pendingChoiceDao?.upsertAll(
                    change.pendingChoices.map { ctx ->
                        PendingChoiceEntity(
                            campaignKey = key,
                            commandId = ctx.commandId.value,
                            gameDay = day,
                            payloadJson = ContractJson.encodeToString(ctx),
                        )
                    },
                )
                is SocialChange.Commands -> {
                    recordSimulationBondsFromCommands(key, day, change.commands)
                    queued += enqueueCommands(key, day, change.commands)
                }
            }
        }
        return queued
    }

    private suspend fun handlePlayerDecision(
        campaign: CampaignEntity,
        playerHeroId: HeroId,
        event: PlayerDecisionEvent,
        latestClansJson: String? = null,
    ): Int {
        val dao = pendingChoiceDao ?: run {
            log.warn(
                DiagLog.line(
                    "player_decision_ignored",
                    "reason" to "pending_choice_dao_unavailable",
                    "campaignKey" to campaign.campaignKey,
                    "commandId" to event.commandId.value,
                    "choiceIndex" to event.choiceIndex,
                ),
            )
            return 0
        }
        val entity = dao.findUnresolvedByCommandId(
            campaignKey = campaign.campaignKey,
            commandId = event.commandId.value,
        ) ?: run {
            log.warn(
                DiagLog.line(
                    "player_decision_ignored",
                    "reason" to "pending_choice_missing",
                    "campaignKey" to campaign.campaignKey,
                    "commandId" to event.commandId.value,
                    "choiceIndex" to event.choiceIndex,
                ),
            )
            return 0
        }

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

        val activeSession = bridgeSessionDao?.active()?.takeIf { it.campaignKey == campaign.campaignKey }
        val liveHeroIds = activeSession
            ?.latestRosterJson
            ?.let { ContractJson.decodeFromString<Map<String, String>>(it).keys.mapTo(hashSetOf(), ::HeroId) }
        val kinshipEdges = specialRelationDao?.findAllByCampaign(campaign.campaignKey).orEmpty().toKinshipEdges()
        val persistedClans = decodeClansMap(latestClansJson ?: activeSession?.latestClansJson)
        val kinshipGraph = KinshipGraph.build(
            persistedEdges = kinshipEdges,
            relationships = relationships.values,
            persistedClans = persistedClans,
        )

        val decisionProcessor = socialSettingsStore?.current()?.let(playerDecisionProcessor::withSettings) ?: playerDecisionProcessor
        val result = decisionProcessor.process(
            context = context,
            choiceIndex = event.choiceIndex,
            playerHeroId = playerHeroId,
            relationships = relationships,
            gameDay = gameDay,
            monthIndex = monthIndex,
            liveHeroIds = liveHeroIds,
            kinshipGraph = kinshipGraph,
        )
        if (!result.resolved) {
            log.warn(
                DiagLog.line(
                    "player_decision_ignored",
                    "reason" to "invalid_choice_index",
                    "campaignKey" to campaign.campaignKey,
                    "commandId" to event.commandId.value,
                    "choiceIndex" to event.choiceIndex,
                ),
            )
            return 0
        }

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
                primaryReasonCode = memory.primaryReasonCode,
                reasonDetails = memory.reasonDetails,
            )
        }
        dao.markResolved(campaign.campaignKey, event.commandId.value, gameDay)
        pendingCommandDao.markAcked(campaign.campaignKey, listOf(event.commandId.value), gameDay)
        recordSimulationBondsFromCommands(campaign.campaignKey, gameDay, result.commands)
        val queued = enqueueCommands(campaign.campaignKey, gameDay, result.commands)
        log.info(
            DiagLog.line(
                "player_decision_resolved",
                "campaignKey" to campaign.campaignKey,
                "commandId" to event.commandId.value,
                "choiceIndex" to event.choiceIndex,
                "gameDay" to gameDay,
                "queuedCommands" to queued,
            ),
        )
        return queued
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
        primaryReasonCode: MemoryReasonCode? = null,
        reasonDetails: List<SocialReasonDto> = emptyList(),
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
                primaryReasonCode = primaryReasonCode?.name,
                reasonDetailsJson = reasonDetails.takeIf { it.isNotEmpty() }?.let { ContractJson.encodeToString(it) },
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

    private suspend fun applySpecialRelationDiff(diff: SpecialRelationSyncDiff) {
        val dao = specialRelationDao ?: return
        if (diff.isEmpty) return
        for (ending in diff.endings) {
            dao.markEnded(ending.id, ending.endReason, ending.endedDay)
        }
        if (diff.inserts.isNotEmpty()) {
            dao.insertAll(diff.inserts)
        }
    }

    private suspend fun recordSimulationBondsFromCommands(
        campaignKey: String,
        gameDay: Int,
        commands: List<ServerCommand>,
    ) {
        val dao = specialRelationDao ?: return
        val bondCommands = commands.filterIsInstance<SetRelationCommand>()
        if (bondCommands.isEmpty()) return
        for (cmd in bondCommands) {
            val currentRows = dao.findAllByCampaign(campaignKey)
            val diff = SpecialRelationReconciler.planSimulationBond(
                campaignKey = campaignKey,
                pair = cmd.pair,
                bond = cmd.relation,
                gameDay = gameDay,
                existingRows = currentRows,
            )
            applySpecialRelationDiff(diff)
        }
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
        specialRole = specialRole,
        aToB = DirectionalStance(
            metrics = RelationMetrics(
                favor = favor,
                respect = respect,
                gratitude = gratitude,
                approval = approval,
            ),
            stage = stageAToB,
        ),
        bToA = DirectionalStance(
            metrics = RelationMetrics(
                favor = favorBToA,
                respect = respectBToA,
                gratitude = gratitudeBToA,
                approval = approvalBToA,
            ),
            stage = stageBToA,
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
        favor = aToB.metrics.favor,
        respect = aToB.metrics.respect,
        gratitude = aToB.metrics.gratitude,
        approval = aToB.metrics.approval,
        favorBToA = bToA.metrics.favor,
        respectBToA = bToA.metrics.respect,
        gratitudeBToA = bToA.metrics.gratitude,
        approvalBToA = bToA.metrics.approval,
        battleCompat = compatibility.battle,
        socialCompat = compatibility.social,
        specialRole = specialRole,
        stageAToB = aToB.stage,
        stageBToA = bToA.stage,
        lastInteractionDay = lastInteractionDay,
        cooldownUntilMonthIndex = cooldownUntilMonthIndex,
        isReverted = false,
    )

    private fun List<io.github.hvtklab.heroai.server.infra.database.entity.SpecialRelationEntity>.toKinshipEdges(): List<DirectedKinshipEdge> =
        mapNotNull { row ->
            if (row.isReverted) return@mapNotNull null
            if (!row.role.isBloodRelative && row.role != io.github.hvtklab.heroai.contract.social.model.SpecialRelationType.SPOUSE) {
                return@mapNotNull null
            }
            DirectedKinshipEdge(HeroId(row.ownerId), HeroId(row.partnerId), row.role)
        }

    private fun decodeClansMap(rawJson: String?): Map<HeroId, Set<String>> {
        if (rawJson.isNullOrBlank()) return emptyMap()
        return runCatching {
            ContractJson.decodeFromString<Map<String, List<String>>>(rawJson)
                .mapKeys { (id, _) -> HeroId(id) }
                .mapValues { (_, clans) -> clans.toSet() }
        }.getOrDefault(emptyMap())
    }
}
