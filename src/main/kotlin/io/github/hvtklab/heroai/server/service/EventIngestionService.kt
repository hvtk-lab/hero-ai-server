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
import io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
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
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CuratedGenealogyCatalogue
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CuratedGenealogyRegistry
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MonthlyMajorEventsProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.ProposalEligibility
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.VanillaCampaignVerifier
import java.util.concurrent.ConcurrentHashMap
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceType
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.domain.social.model.priorityRank
import io.github.hvtklab.heroai.server.domain.social.seeding.HistoricalRelationSeeder
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettingsStore
import io.github.hvtklab.heroai.server.infra.database.dao.BondEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.BridgeSessionDao
import io.github.hvtklab.heroai.server.infra.database.dao.FamilyEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.HeroDirectoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.OrganizationEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.CampaignDao
import io.github.hvtklab.heroai.server.infra.database.dao.MemoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.NativeOutgoingBaselineDao
import io.github.hvtklab.heroai.server.infra.database.dao.PendingChoiceDao
import io.github.hvtklab.heroai.server.infra.database.dao.PendingCommandDao
import io.github.hvtklab.heroai.server.infra.database.dao.PlayerCrushDao
import io.github.hvtklab.heroai.server.infra.database.dao.RelationshipDao
import io.github.hvtklab.heroai.server.infra.database.dao.SocialBondDao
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
    private val bondEvidenceDao: BondEvidenceDao? = null,
    private val socialBondDao: SocialBondDao? = null,
    private val nativeOutgoingBaselineDao: NativeOutgoingBaselineDao? = null,
    private val familyEvidenceDao: FamilyEvidenceDao? = null,
    private val organizationEvidenceDao: OrganizationEvidenceDao? = null,
    private val heroDirectoryDao: HeroDirectoryDao? = null,
    private val nanoTime: () -> Long = System::nanoTime,
    private val slowThresholdMs: Long = SLOW_THRESHOLD_MS,
    private val slowLog: (String) -> Unit = { logger.warn(it) },
    private val log: Logger = DiagLog.bridge,
    private val curatedPacks: () -> List<CuratedGenealogyCatalogue> = { CuratedGenealogyRegistry.ALL_PACKS },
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

    private data class RetainedScenarioProfile(
        val sessionEpoch: Long?,
        val gameDay: Int,
        val profile: NativeScenarioProfileSnapshot,
    )

    private val retainedProfiles = ConcurrentHashMap<String, RetainedScenarioProfile>()

    /** Clears retained scenario proof on rewind or session change (R6). */
    fun invalidateCampaign(campaignKey: String) {
        retainedProfiles.remove(campaignKey)
    }

    /** Returns the last runtime observation for fresh verification retained for [campaignKey], if any. */
    internal fun retainedProfileFor(campaignKey: String): NativeScenarioProfileSnapshot? =
        retainedProfiles[campaignKey]?.profile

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
            var batchScenarioProfile: NativeScenarioProfileSnapshot? = null
            var batchTickDay: Int? = null
            val previousProfile = retainedProfiles[campaign.campaignKey]

            for (event in request.events) {
                when (event) {
                    is BattleEndedEvent -> {
                        queuedInBatch += handleBattleEnded(request.campaignKey.value, playerHeroId, event, latestRosterJson)
                        campaign = advanceTimeline(campaign, event.date)
                    }

                    is DayTickEvent -> {
                        if (event.heroes.isNotEmpty()) {
                            latestRosterJson = ContractJson.encodeToString(event.heroes.associate { it.heroId.value to it.name })
                        }
                        val effectiveProfile = mergeSameTickProfile(event)
                        batchScenarioProfile = effectiveProfile
                        batchTickDay = event.date.gameDay
                        val legacyTick = event.auditNativeSocial(playerHeroId) { audits.add(it) }
                        val outcome = handleDayTick(campaign, playerHeroId, legacyTick, event, effectiveProfile, audits, request.sessionEpoch)
                        campaign = outcome.campaign
                        queuedInBatch += outcome.queuedCommands
                        loggedSlowDayTick = loggedSlowDayTick || outcome.loggedSlow
                    }

                    is PlayerDecisionEvent -> {
                        event.date?.let { campaign = advanceTimeline(campaign, it) }
                        val replyDate = event.date ?: GameDate(campaign.lastSeenYear, campaign.lastSeenMonth, campaign.lastSeenDay)
                        val profileForReply = if (batchTickDay?.let { it <= replyDate.gameDay } == true) {
                            batchScenarioProfile
                        } else {
                            previousProfile
                                ?.takeIf { it.sessionEpoch == request.sessionEpoch && it.gameDay <= replyDate.gameDay }
                                ?.profile
                        }
                        queuedInBatch += handlePlayerDecision(campaign, playerHeroId, event, profileForReply, latestRosterJson)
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
    /**
     * Combines an existing [DayTickEvent.scenarioProfile] with complete same-tick `liveFamily` records
     * so Bridge can omit already-captured living heroes from `anchorFamilies` without losing proof.
     * Never fabricates a profile when `scenarioProfile` is null, and marks any conflicting duplicate
     * incomplete so only the affected family pack is rejected.
     */
    private fun mergeSameTickProfile(event: DayTickEvent): NativeScenarioProfileSnapshot? {
        val base = event.scenarioProfile ?: return null
        val merged = linkedMapOf<HeroId, io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot>()
        base.anchorFamilies?.let { merged.putAll(it) }
        for (hero in event.heroes) {
            val live = hero.nativeSocial?.liveFamily ?: continue
            if (live.fathers == null || live.mothers == null || live.children == null || live.siblings == null) continue
            val existing = merged[hero.heroId]
            if (existing == null) {
                merged[hero.heroId] = live
            } else if (existing != live) {
                merged[hero.heroId] = io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot()
            }
        }
        return base.copy(anchorFamilies = merged.ifEmpty { null })
    }

    private suspend fun handleDayTick(
        campaign: CampaignEntity,
        playerHeroId: HeroId,
        event: DayTickEvent,
        rawEvent: DayTickEvent,
        effectiveProfile: NativeScenarioProfileSnapshot?,
        audits: MutableList<String>,
        sessionEpoch: Long? = null,
    ): DayTickOutcome {
        val tickStartNs = nanoTime()
        val gameDay = event.date.gameDay
        val clock = SocialClock(campaign.lastSocialGameDay, campaign.lastDecayMonthIndex, campaign.historicalSeeded)
        val tick = socialDays.plan(event, clock, socialSettingsStore?.current())
        val key = campaign.campaignKey
        val loadAllBonds = tick.needsAllBonds || (tick.hasRoster && (nativeOutgoingBaselineDao != null || familyEvidenceDao != null))
        familyEvidenceDao?.recordFamilyEvidence(key, rawEvent)
        organizationEvidenceDao?.recordOrganizationEvidence(key, playerHeroId.value, rawEvent)
        bondEvidenceDao?.recordBondEvidence(key, rawEvent)
        heroDirectoryDao?.let { HeroDirectoryRecorder.record(it, key, rawEvent) }
        val existingRelationshipsRaw = if (loadAllBonds || tick.hasRoster) {
            relationshipDao.findActiveByCampaign(key, participant = if (loadAllBonds) null else playerHeroId.value)
                .associate { entity ->
                    val pair = HeroPair(HeroId(entity.heroAId), HeroId(entity.heroBId))
                    pair to entity.toRelationship(pair)
                }
        } else emptyMap()
        val unackedEntities = if (tick.hasRoster || loadAllBonds) {
            pendingCommandDao.findUnacked(key)
        } else emptyList()
        val unackedCommands = unackedEntities.mapNotNull { decodeStoredCommand(it.payloadJson) }
        val pendingMetricPairs = unackedCommands.mapNotNullTo(hashSetOf()) {
            (it as? AdjustRelationMetricsCommand)?.pair
        }
        val pendingRepairs = unackedCommands.filterIsInstance<RevokeRelationCommand>().mapTo(hashSetOf()) { it.pair }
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
        val loadedActiveChoices = if (pendingChoiceDao != null) {
            pendingChoiceDao.findActiveUnresolved(key).map { ContractJson.decodeFromString<PendingChoiceContext>(it.payloadJson) }
        } else emptyList()
        val markedCrushes = if (tick.hasRoster && playerCrushDao != null) {
            playerCrushDao.findHeroIdsByCampaign(key).mapTo(hashSetOf(), ::HeroId)
        } else emptySet()
        val needsBondLifecycle = tick.hasRoster || loadAllBonds
        val existingBondRows = if (needsBondLifecycle && socialBondDao != null) {
            socialBondDao.findAllByCampaign(key)
        } else emptyList()
        val initialActiveBonds = if (existingBondRows.isEmpty()) emptyMap() else SocialBondReconciler.effectiveActiveBonds(existingBondRows)
        val existing = if (initialActiveBonds.isEmpty()) {
            existingRelationshipsRaw
        } else {
            existingRelationshipsRaw.mapValues { (pair, rel) ->
                val bond = initialActiveBonds[pair]
                if (bond == rel.bond) rel else rel.copy(bond = bond)
            }
        }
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

        val familyEvidence = if (familyEvidenceDao != null && (tick.needsChoices || loadedActiveChoices.isNotEmpty() || tick.hasRoster)) {
            val snap = familyEvidenceDao.snapshotAt(key, gameDay)
            val orgSnap = organizationEvidenceDao?.snapshotAt(key, gameDay)
            PreparedFamilyEvidence.prepare(
                campaignKey = key,
                cutoffDay = gameDay,
                edges = snap.edges,
                coverage = snap.coverage,
                scenarioId = campaign.scenarioId,
                organizationEdges = orgSnap?.edges.orEmpty(),
                organizationCoverage = orgSnap?.coverage.orEmpty(),
                scenarioProfile = effectiveProfile,
            ).also {
                if (effectiveProfile != null) {
                    retainedProfiles[key] = RetainedScenarioProfile(sessionEpoch, gameDay, effectiveProfile)
                } else {
                    retainedProfiles.remove(key)
                }
            }
        } else {
            if (effectiveProfile == null) {
                retainedProfiles.remove(key)
            }
            null
        }

        // Defer disappearance to the current kinship decision, never to the history of a different bond.
        val protectedKinshipPairs = if (familyEvidence == null) emptySet() else existingBondRows.asSequence()
            .filter {
                !it.isReverted &&
                    it.status == SocialBondStatus.ACTIVE &&
                    it.bondType != BondType.SPOUSE &&
                    it.heroAId != playerHeroId.value &&
                    it.heroBId != playerHeroId.value
            }
            .map { HeroPair.of(HeroId(it.heroAId), HeroId(it.heroBId)) }
            .distinct()
            .filter { familyEvidence.hasConfirmedKinship(it.heroA.value, it.heroB.value) }
            .toSet()

        val bondDiff = if (tick.hasRoster && socialBondDao != null) {
            val bondSnap = bondEvidenceDao?.snapshotAt(key, gameDay)
            SocialBondReconciler.reconcile(
                campaignKey = key,
                playerHeroId = playerHeroId,
                gameDay = gameDay,
                heroes = rawEvent.heroes,
                existingEpisodes = existingBondRows,
                activeBondEdges = bondSnap?.edges.orEmpty(),
                latestBondCoverage = bondSnap?.coverage.orEmpty(),
                pendingBondPairs = pendingBondPairs,
                deceasedHeroIds = rawEvent.deceasedHeroIds,
                protectedKinshipPairs = protectedKinshipPairs,
                useCurrentTickObservations = true,
            ).also { diff ->
                applySocialBondDiff(diff)
                audits.addAll(diff.conflictLogs)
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
            SocialBondSyncDiff()
        }
        // Reload after applySocialBondDiff so newly inserted rows carry positive SQLite ids.
        // F6: Keep bond rows loaded on empty-roster monthly decay ticks so protected bonds never decay.
        val persistedBondRows = if (needsBondLifecycle && socialBondDao != null) {
            if (bondDiff.isEmpty) existingBondRows else socialBondDao.findAllByCampaign(key)
        } else {
            emptyList()
        }
        val activeBondsNow = SocialBondReconciler.effectiveActiveBonds(persistedBondRows)
        val unverifiedBondsNow = SocialBondReconciler.unverifiedBonds(persistedBondRows)
        val existingHydrated = if (activeBondsNow.isEmpty() && existing.values.none { it.bond != null }) {
            existing
        } else {
            existing.mapValues { (pair, rel) ->
                val bond = activeBondsNow[pair]
                if (bond == rel.bond) rel else rel.copy(bond = bond)
            }
        }
        val severedPairs = if (tick.hasRoster && socialBondDao != null) {
            SocialBondReconciler.severedPairs(existingBondRows, bondDiff)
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
                existingRelationships = existingHydrated,
                existingBaselines = existingBaselines,
                freshPendingBondPairs = freshPendingBondPairs + pendingBondPairs + protectedKinshipPairs,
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
                existingHydrated
            } else {
                existingHydrated + outgoingDiff.updatedRelationships.associateBy { it.pair }
            }
        } else {
            existingHydrated
        }

        // Reconcile player crush marks using unified ACTIVE/UNVERIFIED/ROMANCE_UNCLASSIFIED helper (R1b) + ProposalEligibility kinship.
        val effectiveCrushes = if (tick.hasRoster && playerCrushDao != null && markedCrushes.isNotEmpty()) {
            val activeBondEdgesNow = bondEvidenceDao?.findEdgesAt(key, gameDay).orEmpty()
            val playerBondPartners = SocialBondReconciler.blockingPlayerCrushPartners(
                playerHeroId = playerHeroId,
                episodes = persistedBondRows,
                bondEdges = activeBondEdgesNow,
            )
            val blocked = mutableListOf<HeroId>()
            val allowed = linkedSetOf<HeroId>()
            for (crushId in markedCrushes) {
                val verdict = PlayerCrushPolicy.evaluate(
                    playerHeroId = playerHeroId,
                    targetHeroId = crushId,
                    hasBlockingSpecialRole = crushId in playerBondPartners,
                    preparedFamily = familyEvidence,
                    familyEvidenceAvailable = true,
                )
                when (verdict) {
                    PlayerCrushEligibility.ALLOWED -> allowed += crushId
                    PlayerCrushEligibility.BLOCKED -> blocked += crushId
                    PlayerCrushEligibility.DEFERRED -> Unit
                }
            }
            if (blocked.isNotEmpty()) {
                val sortedBlocked = blocked.sortedBy { it.value }
                for (crushId in sortedBlocked) {
                    playerCrushDao.delete(key, crushId.value)
                }
                audits.add(
                    DiagLog.line(
                        "player_crush_reconcile",
                        "gameDay" to gameDay,
                        "clearedCount" to sortedBlocked.size,
                        "clearedHeroIds" to sortedBlocked.joinToString(",") { it.value },
                    ),
                )
            }
            allowed
        } else {
            markedCrushes
        }

        // Run historical seeding before KinshipBondReconciler so seeding cannot reintroduce a repaired bond.
        val seededRelationships = if (tick.hasRoster) tick.seedIfNeeded(workingExisting) else emptyList()
        val seededExisting = if (seededRelationships.isEmpty()) {
            workingExisting
        } else {
            relationshipDao.upsertAll(seededRelationships.map { it.toEntity(key, gameDay) })
            workingExisting + seededRelationships.associateBy { it.pair }
        }

        // Reconcile legacy NPC-to-NPC bonds against confirmed #66 / verified curated kinship.
        val kinshipEffectiveBonds = if (tick.hasRoster && familyEvidence != null && socialBondDao != null) {
            val activeRowsNow = persistedBondRows.filter { !it.isReverted && it.status == SocialBondStatus.ACTIVE }
            val kinshipDiff = KinshipBondReconciler.reconcile(
                playerHeroId = playerHeroId,
                gameDay = gameDay,
                heroes = rawEvent.heroes,
                relationships = seededExisting,
                activeBondEpisodes = activeRowsNow,
                familyEvidence = familyEvidence,
                pendingBondPairs = pendingBondPairs,
                nextCommandId = nextCommandId,
            )
            val native = kinshipDiff.commands
            val nativePairs = native.mapTo(hashSetOf()) { it.pair }
            val refused = if (native.isEmpty()) emptySet() else pendingCommandDao.refusedRepairs(key)
                .mapNotNull { row ->
                    val cmd = decodeStoredCommand(row.payloadJson) as? RevokeRelationCommand ?: return@mapNotNull null
                    val prior = storedRepair(row.payloadJson) ?: return@mapNotNull null
                    val next = kinshipDiff.repairs[cmd.pair]
                    cmd.pair.takeIf { next?.bond == prior.bond && next.episodeIds == prior.episodeIds }
                }.toSet()
            for ((pair, repair) in kinshipDiff.repairs) {
                if (pair !in nativePairs) repair.finish(key, pair, gameDay, socialBondDao, relationshipDao)
            }
            val local = kinshipDiff.updatedRelationships.filter { it.pair !in nativePairs }
            val captureId = rawEvent.repairSnapshotId
            val authorized = if (captureId.isNullOrBlank()) emptyList() else native
                .filterNot { it.pair in refused }
                .map { it.copy(repairSnapshotId = captureId) }
            val queued = enqueueCommands(key, gameDay, authorized, kinshipDiff.repairs)
            pendingRepairs.addAll(authorized.map { it.pair })
            pendingBondPairs.addAll(pendingRepairs)
            audits.addAll(kinshipDiff.auditLines)
            Pair(seededExisting + local.associateBy { it.pair }, queued)
        } else {
            Pair(seededExisting, 0)
        }
        val reconciledBonds = kinshipEffectiveBonds.first.mapValues { (pair, rel) ->
            if (rel.bond == null && rel.maxPoints >= FriendshipStages.DEEP_BOND_THRESHOLD &&
                familyEvidence?.hasConfirmedKinship(pair.heroA.value, pair.heroB.value) == true
            ) {
                rel.copy(aToB = rel.aToB.copy(capAtBestFriend = true), bToA = rel.bToA.copy(capAtBestFriend = true))
            } else rel
        }
        val kinshipQueuedCommands = kinshipEffectiveBonds.second

        // Withdraw any open proposal or love-rival offer affected by current evidence, even between monthly runs.
        val activeChoices = if (loadedActiveChoices.isNotEmpty() && pendingChoiceDao != null) {
            val remaining = mutableListOf<PendingChoiceContext>()
            for (choice in loadedActiveChoices) {
                val (a, b, action) = when (choice) {
                    is PendingChoiceContext.Proposal -> Triple(playerHeroId, choice.npcId, choice.kind)
                    is PendingChoiceContext.LoveRival -> Triple(
                        choice.suitorId,
                        choice.crushId,
                        if (choice.isMarriage) ProposalKind.MARRY else ProposalKind.CONFESS,
                    )
                }
                val check = ProposalEligibility.checkByIds(a, b, action, directBloodRelative = false, familyEvidence = familyEvidence)
                if (!check.isAllowed) {
                    pendingChoiceDao.markResolved(key, choice.commandId.value, gameDay)
                    pendingCommandDao.markAcked(key, listOf(choice.commandId.value), gameDay)
                    audits.add(
                        DiagLog.line(
                            "proposal_withdrawn",
                            "route" to "day_tick",
                            "commandId" to choice.commandId.value,
                            "kind" to action.name,
                            "decision" to check.decision.name,
                            "reason" to check.reason,
                            "sources" to check.sources.joinToString(",") { it.name },
                            "gameDay" to gameDay,
                        ),
                    )
                } else {
                    remaining += choice
                }
            }
            remaining
        } else {
            loadedActiveChoices
        }

        // Prevent conflicting mutations on pairs with UNVERIFIED legacy bond episodes.
        val effectivePendingBondPairs = pendingBondPairs + unverifiedBondsNow.keys
        val diff = tick.process(
            player = playerHeroId,
            existing = reconciledBonds,
            pendingMetricPairs = pendingMetricPairs,
            activeChoices = activeChoices,
            markedCrushes = effectiveCrushes,
            pendingBondPairs = effectivePendingBondPairs,
            severedPairs = severedPairs,
            familyEvidence = familyEvidence,
            alreadySeeded = true,
            pendingRepairs = pendingRepairs + unverifiedBondsNow.keys,
        )
        val afterEvalNs = nanoTime()
        val queued = kinshipQueuedCommands + persistSocialChanges(key, playerHeroId, gameDay, diff.changes)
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
                    val allowed = recordSimulationBondsFromCommands(key, day, change.commands)
                    queued += enqueueCommands(key, day, allowed)
                }
            }
        }
        return queued
    }

    private suspend fun handlePlayerDecision(
        campaign: CampaignEntity,
        playerHeroId: HeroId,
        event: PlayerDecisionEvent,
        scenarioProfile: NativeScenarioProfileSnapshot? = null,
        latestRosterJson: String? = null,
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

        val relationshipsRaw = relationshipDao.findActiveByCampaign(campaign.campaignKey)
            .associate { row ->
                val pair = HeroPair(HeroId(row.heroAId), HeroId(row.heroBId))
                pair to row.toRelationship(pair)
            }
        val allBondRows = socialBondDao?.findAllByCampaign(campaign.campaignKey).orEmpty()
        val activeBonds = if (allBondRows.isEmpty()) emptyMap() else SocialBondReconciler.effectiveActiveBonds(allBondRows)
        val unverifiedBonds = if (allBondRows.isEmpty()) emptyMap() else SocialBondReconciler.unverifiedBonds(allBondRows)
        val activeBondEdgesAtCutoff = bondEvidenceDao?.findEdgesAt(campaign.campaignKey, gameDay).orEmpty()
        val activeUnclassifiedRomancePairs = activeBondEdgesAtCutoff
            .filter { !it.isReverted && it.bondType == BondEvidenceType.ROMANCE_UNCLASSIFIED }
            .mapTo(hashSetOf()) { HeroPair.of(HeroId(it.ownerId), HeroId(it.targetId)) }
        val activeRomancePartnersByHero = linkedMapOf<HeroId, MutableSet<HeroId>>().apply {
            fun link(a: HeroId, b: HeroId) {
                if (a == b) return
                getOrPut(a) { linkedSetOf() }.add(b)
                getOrPut(b) { linkedSetOf() }.add(a)
            }
            for ((pair, bond) in activeBonds) {
                if (bond == BondType.BELOVED || bond == BondType.LOVER || bond == BondType.SPOUSE) {
                    link(pair.heroA, pair.heroB)
                }
            }
            for (edge in activeBondEdgesAtCutoff) {
                if (edge.isReverted) continue
                if (edge.bondType == BondEvidenceType.BELOVED ||
                    edge.bondType == BondEvidenceType.LOVER ||
                    edge.bondType == BondEvidenceType.SPOUSE ||
                    edge.bondType == BondEvidenceType.ROMANCE_UNCLASSIFIED
                ) {
                    link(HeroId(edge.ownerId), HeroId(edge.targetId))
                }
            }
        }
        val pendingRepairs = pendingCommandDao.findUnacked(campaign.campaignKey)
            .mapNotNull { decodeStoredCommand(it.payloadJson) as? RevokeRelationCommand }
            .mapTo(hashSetOf()) { it.pair }
        val relationships = if (activeBonds.isEmpty()) relationshipsRaw else relationshipsRaw.mapValues { (pair, rel) ->
            val bond = activeBonds[pair]
            if (bond == null) rel else rel.copy(bond = bond)
        }

        val liveHeroIds = (latestRosterJson ?: bridgeSessionDao?.active()
            ?.takeIf { it.campaignKey == campaign.campaignKey }
            ?.latestRosterJson)
            ?.let { ContractJson.decodeFromString<Map<String, String>>(it).keys.mapTo(hashSetOf(), ::HeroId) }

        val familyEvidence = if (familyEvidenceDao != null) {
            val snap = familyEvidenceDao.snapshotAt(campaign.campaignKey, gameDay)
            val orgSnap = organizationEvidenceDao?.snapshotAt(campaign.campaignKey, gameDay)
            PreparedFamilyEvidence.prepare(
                campaignKey = campaign.campaignKey,
                cutoffDay = gameDay,
                edges = snap.edges,
                coverage = snap.coverage,
                scenarioId = campaign.scenarioId,
                organizationEdges = orgSnap?.edges.orEmpty(),
                organizationCoverage = orgSnap?.coverage.orEmpty(),
                scenarioProfile = scenarioProfile,
            )
        } else {
            null
        }
        val (checkA, checkB) = when (context) {
            is PendingChoiceContext.Proposal -> playerHeroId to context.npcId
            is PendingChoiceContext.LoveRival -> context.suitorId to context.crushId
        }
        val targetPair = if (checkA != checkB) HeroPair.of(checkA, checkB) else null
        val wouldMutateBond = when (context) {
            is PendingChoiceContext.Proposal -> event.choiceIndex == 0
            is PendingChoiceContext.LoveRival -> event.choiceIndex != 3
        }
        // F5 & R1: Defer conflicting replies against UNVERIFIED, unclassified-romance, or pending-repair episodes
        // (and higher-priority active bonds) without changing bonds, cooldowns, memories, or queueing commands.
        if (wouldMutateBond && targetPair != null && targetPair in (unverifiedBonds.keys + pendingRepairs)) {
            log.info(
                DiagLog.line(
                    "player_decision_deferred",
                    "reason" to if (targetPair in unverifiedBonds) "unverified_bond_episode" else "pending_repair",
                    "campaignKey" to campaign.campaignKey,
                    "commandId" to event.commandId.value,
                    "gameDay" to gameDay,
                ),
            )
            return 0
        }
        if (wouldMutateBond && targetPair != null && targetPair in activeUnclassifiedRomancePairs &&
            (context is PendingChoiceContext.Proposal || context is PendingChoiceContext.LoveRival)
        ) {
            log.info(
                DiagLog.line(
                    "player_decision_deferred",
                    "reason" to "unclassified_romance_evidence",
                    "campaignKey" to campaign.campaignKey,
                    "commandId" to event.commandId.value,
                    "gameDay" to gameDay,
                ),
            )
            return 0
        }
        // Off-roster partners still count unless their death is confirmed at the reply cutoff.
        val thirdParties = when {
            !wouldMutateBond -> emptySet()
            context is PendingChoiceContext.Proposal &&
                (context.kind == ProposalKind.CONFESS || context.kind == ProposalKind.MARRY) ->
                activeRomancePartnersByHero[context.npcId].orEmpty() - playerHeroId
            context is PendingChoiceContext.LoveRival ->
                (activeRomancePartnersByHero[context.suitorId].orEmpty() - context.crushId) +
                    (activeRomancePartnersByHero[context.crushId].orEmpty() - context.suitorId)
            else -> emptySet()
        }
        val blockedByThirdPartyRomance = when {
            thirdParties.isEmpty() -> false
            thirdParties.any { it in liveHeroIds.orEmpty() } -> true
            else -> {
                val deceased = heroDirectoryDao?.findLatestAt(campaign.campaignKey, gameDay).orEmpty()
                    .filter { it.status == LookupPartnerStatus.DECEASED }
                    .mapTo(hashSetOf()) { HeroId(it.heroId) }
                thirdParties.any { it !in deceased }
            }
        }
        if (blockedByThirdPartyRomance) {
            log.info(
                DiagLog.line(
                    "player_decision_deferred",
                    "reason" to "third_party_romance_evidence",
                    "campaignKey" to campaign.campaignKey,
                    "commandId" to event.commandId.value,
                    "gameDay" to gameDay,
                ),
            )
            return 0
        }
        if (wouldMutateBond && targetPair != null && context is PendingChoiceContext.Proposal) {
            val proposedBond = when (context.kind) {
                ProposalKind.SWORN -> BondType.SWORN_BOND
                ProposalKind.CONFESS -> BondType.BELOVED
                ProposalKind.MARRY -> BondType.SPOUSE
            }
            val currentActive = activeBonds[targetPair]
            if (currentActive != null && currentActive.priorityRank() > proposedBond.priorityRank()) {
                log.info(
                    DiagLog.line(
                        "player_decision_deferred",
                        "reason" to "higher_priority_active_bond",
                        "campaignKey" to campaign.campaignKey,
                        "commandId" to event.commandId.value,
                        "activeBond" to currentActive.name,
                        "proposedBond" to proposedBond.name,
                        "gameDay" to gameDay,
                    ),
                )
                return 0
            }
        }
        // R6 (T14): If a reply targets two anchors in the same curated pack in a vanilla scenario without
        // verified proof (e.g., after restart or session switch), keep the offer pending until fresh proof arrives.
        val sharesCuratedPack = CuratedGenealogyRegistry.sharesPack(checkA.value, checkB.value, curatedPacks())
        if (sharesCuratedPack &&
            campaign.scenarioId in VanillaCampaignVerifier.VERIFIED_VANILLA_SCENARIO_IDS &&
            scenarioProfile == null &&
            (context is PendingChoiceContext.LoveRival || event.choiceIndex == 0)
        ) {
            log.info(
                DiagLog.line(
                    "player_decision_deferred",
                    "reason" to "missing_scenario_profile_proof",
                    "campaignKey" to campaign.campaignKey,
                    "commandId" to event.commandId.value,
                    "gameDay" to gameDay,
                ),
            )
            return 0
        }
        val decisionProcessor = socialSettingsStore?.current()?.let(playerDecisionProcessor::withSettings) ?: playerDecisionProcessor
        val result = decisionProcessor.process(
            context = context,
            choiceIndex = event.choiceIndex,
            playerHeroId = playerHeroId,
            relationships = relationships,
            gameDay = gameDay,
            monthIndex = monthIndex,
            liveHeroIds = liveHeroIds,
            familyEvidence = familyEvidence,
            directBloodRelative = false,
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
        if (result.withdrawn) {
            dao.markResolved(campaign.campaignKey, event.commandId.value, gameDay)
            pendingCommandDao.markAcked(campaign.campaignKey, listOf(event.commandId.value), gameDay)
            log.info(
                DiagLog.line(
                    "player_decision_withdrawn",
                    "campaignKey" to campaign.campaignKey,
                    "commandId" to event.commandId.value,
                    "choiceIndex" to event.choiceIndex,
                    "gameDay" to gameDay,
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
        val allowedCommands = recordSimulationBondsFromCommands(campaign.campaignKey, gameDay, result.commands)
        val queued = enqueueCommands(campaign.campaignKey, gameDay, allowedCommands)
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

    private suspend fun applySocialBondDiff(diff: SocialBondSyncDiff) {
        val dao = socialBondDao ?: return
        if (diff.isEmpty) return
        for (ending in diff.endings) {
            dao.markEnded(ending.id, ending.endReason, ending.endedDay)
        }
        for (confirmation in diff.confirmations) {
            dao.markNativeConfirmed(confirmation.id, confirmation.confirmedDay)
        }
        if (diff.inserts.isNotEmpty()) {
            dao.insertAll(diff.inserts)
        }
    }

    private suspend fun recordSimulationBondsFromCommands(
        campaignKey: String,
        gameDay: Int,
        commands: List<ServerCommand>,
    ): List<ServerCommand> {
        val dao = socialBondDao ?: return commands
        if (commands.none { it is SetRelationCommand }) return commands
        val allowed = mutableListOf<ServerCommand>()
        for (cmd in commands) {
            if (cmd !is SetRelationCommand) {
                allowed += cmd
                continue
            }
            val currentRows = dao.findAllByCampaign(campaignKey)
            val diff = SocialBondReconciler.planSimulationBond(
                campaignKey = campaignKey,
                pair = cmd.pair,
                bond = cmd.relation,
                gameDay = gameDay,
                existingEpisodes = currentRows,
            )
            if (diff.blocked) {
                log.warn(
                    DiagLog.line(
                        "simulation_bond_blocked",
                        "campaignKey" to campaignKey,
                        "pair" to "${cmd.pair.heroA.value}:${cmd.pair.heroB.value}",
                        "bond" to cmd.relation.name,
                        "gameDay" to gameDay,
                    ),
                )
                continue
            }
            applySocialBondDiff(diff)
            allowed += cmd
        }
        return allowed
    }

    /**
     * Complexity: Time `O(C * log K)` (JSON encode + Room batch insert), Space `O(C)` where `C = commands.size`, `K = queued rows`.
     */
    private suspend fun enqueueCommands(
        campaignKey: String,
        gameDay: Int,
        commands: List<ServerCommand>,
        repairs: Map<HeroPair, KinshipRepair> = emptyMap(),
    ): Int {
        if (commands.isEmpty()) return 0
        pendingCommandDao.insertAll(
            commands.map { command ->
                PendingCommandEntity(
                    commandId = command.commandId.value,
                    campaignKey = campaignKey,
                    gameDay = gameDay,
                    payloadJson = encodeStoredCommand(command, (command as? RevokeRelationCommand)?.let { repairs[it.pair] }),
                )
            },
        )
        return commands.size
    }

    private fun RelationshipEntity.toRelationship(pair: HeroPair): Relationship = Relationship(
        pair = pair,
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
        stageAToB = aToB.stage,
        stageBToA = bToA.stage,
        lastInteractionDay = lastInteractionDay,
        cooldownUntilMonthIndex = cooldownUntilMonthIndex,
        isReverted = false,
    )
}
