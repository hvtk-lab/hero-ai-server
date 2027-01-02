package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.session.ContractProtocol
import io.github.hvtklab.heroai.contract.session.ServerSyncSessionResponse
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.CampaignKey
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.session.ServerStatusDto
import io.github.hvtklab.heroai.server.domain.campaign.CampaignKeyHasher
import io.github.hvtklab.heroai.server.infra.database.dao.CampaignDao
import io.github.hvtklab.heroai.server.infra.database.dao.BridgeSessionDao
import io.github.hvtklab.heroai.server.infra.database.dao.FamilyEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.HeroDirectoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.HeroIdentityDao
import io.github.hvtklab.heroai.server.infra.database.dao.OrganizationEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.MemoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.NativeOutgoingBaselineDao
import io.github.hvtklab.heroai.server.infra.database.dao.PendingChoiceDao
import io.github.hvtklab.heroai.server.infra.database.dao.PendingCommandDao
import io.github.hvtklab.heroai.server.infra.database.dao.BondEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.RelationshipDao
import io.github.hvtklab.heroai.server.infra.database.dao.SocialBondDao
import io.github.hvtklab.heroai.server.infra.database.entity.CampaignEntity
import io.github.hvtklab.heroai.server.infra.database.entity.BridgeSessionEntity
import io.github.hvtklab.heroai.server.logging.DiagLog
import java.util.concurrent.atomic.AtomicReference
import org.slf4j.Logger
import org.slf4j.LoggerFactory

internal data class SessionSyncLatency(
    val campaignKey: String,
    val gameDay: Int,
    val isRewind: Boolean,
    val rewindMs: Long,
    val upsertMs: Long,
    val totalMs: Long,
) {
    fun formatSlowLog(): String =
        "Slow SessionSync: campaign=$campaignKey day=$gameDay rewind=$isRewind " +
            "totalMs=$totalMs (rewindMs=$rewindMs, upsertMs=$upsertMs)"
}

class SessionService(
    private val campaignDao: CampaignDao,
    private val memoryDao: MemoryDao,
    private val relationshipDao: RelationshipDao,
    private val pendingCommandDao: PendingCommandDao,
    private val transactionRunner: TransactionRunner,
    private val serverVersion: String = BUILD_VERSION,
    private val pendingChoiceDao: PendingChoiceDao? = null,
    private val bridgeSessionDao: BridgeSessionDao? = null,
    private val bondEvidenceDao: BondEvidenceDao? = null,
    private val socialBondDao: SocialBondDao? = null,
    private val nativeOutgoingBaselineDao: NativeOutgoingBaselineDao? = null,
    private val familyEvidenceDao: FamilyEvidenceDao? = null,
    private val organizationEvidenceDao: OrganizationEvidenceDao? = null,
    private val heroDirectoryDao: HeroDirectoryDao? = null,
    private val heroIdentityDao: HeroIdentityDao? = null,
    private val nanoTime: () -> Long = System::nanoTime,
    private val slowSyncThresholdMs: Long = SLOW_SYNC_THRESHOLD_MS,
    private val slowLog: (String) -> Unit = { logger.warn(it) },
    private val log: Logger = DiagLog.session,
    private val onCampaignReset: (String) -> Unit = {},
) {
    internal companion object {
        const val PROTOCOL_VERSION = ContractProtocol.VERSION
        const val SLOW_SYNC_THRESHOLD_MS = 500L
        val BUILD_VERSION = SessionService::class.java.`package`.implementationVersion ?: "dev"
        private val logger = LoggerFactory.getLogger(SessionService::class.java)
        private fun nanosToMs(nanos: Long): Long = (nanos / 1_000_000L).coerceAtLeast(0L)
    }

    private val activeCampaignKey = AtomicReference<CampaignKey?>(null)

    /**
     * Registers or updates campaign timeline cursor, soft-reverting future state on save-load rewind.
     *
     * Complexity: Time `O(log M + log R + log Q + K_rev)` on rewind (indexed SQLite range updates across
     * `K_rev` future rows); `O(log C)` when advancing forward (`C` = campaigns).
     */
    suspend fun syncSession(request: BridgeSyncSessionRequest): ServerSyncSessionResponse {
        if (request.schemaVersion != PROTOCOL_VERSION) {
            log.warn(
                DiagLog.line(
                    "session_sync_conflict",
                    "reason" to "unsupported_protocol",
                    "schemaVersion" to request.schemaVersion,
                    "expectedVersion" to PROTOCOL_VERSION,
                    "playerId" to request.campaign.playerId.value,
                    "scenarioId" to request.campaign.scenarioId.value,
                ),
            )
            throw BridgeSessionConflict("unsupported_protocol")
        }
        val key = CampaignKeyHasher.hash(request.campaign)
        val incomingDay = request.currentDate.gameDay
        val incomingMonthIndex = request.currentDate.inWholeMonths
        val epoch = request.sessionEpoch
        val syncStartNs = nanoTime()
        var isRewind = false
        var rewindMs = 0L
        var upsertMs = 0L
        var committedAudit: String? = null
        val response = transactionRunner.inTransaction(afterCommit = {
            committedAudit?.let { audit ->
                val priorLegacyKey = activeCampaignKey.getAndSet(if (epoch == null) key else null)
                if (isRewind || epoch != null || priorLegacyKey != key) {
                    onCampaignReset(key.value)
                }
                if (isRewind) log.warn(audit) else log.info(audit)
            }
        }) {
            if (epoch == null) {
                bridgeSessionDao.requireNoActiveSession(key.value, "session_sync_conflict", log)
            } else {
                val active = bridgeSessionDao?.active()
                if (epoch <= 0) {
                    log.warn(
                        DiagLog.line(
                            "session_sync_conflict",
                            "reason" to "invalid_epoch",
                            "campaignKey" to key.value,
                            "requestedEpoch" to epoch,
                            "incomingDay" to incomingDay,
                        ),
                    )
                    throw BridgeSessionConflict("invalid_epoch")
                }
                if (active != null && epoch <= active.epoch) {
                    if (epoch == active.epoch && key.value == active.campaignKey) {
                        log.info(
                            DiagLog.line(
                                "session_sync_replay",
                                "campaignKey" to key.value,
                                "epoch" to epoch,
                                "rewoundFromDay" to active.rewoundFromDay,
                                "incomingDay" to incomingDay,
                            ),
                        )
                        return@inTransaction ServerSyncSessionResponse(key, active.rewoundFromDay, active.serverVersion, epoch)
                    }
                    log.warn(
                        DiagLog.line(
                            "session_sync_conflict",
                            "reason" to "stale_session",
                            "campaignKey" to key.value,
                            "requestedEpoch" to epoch,
                            "activeCampaignKey" to active.campaignKey,
                            "activeEpoch" to active.epoch,
                        ),
                    )
                    throw BridgeSessionConflict("stale_session", active.epoch)
                }
            }
            val existing = campaignDao.findByKey(key.value)
            val rewoundFromDay = existing?.lastSeenGameDay?.takeIf { incomingDay < it }
            isRewind = rewoundFromDay != null
            if (rewoundFromDay != null) {
                val rewindStartNs = nanoTime()
                memoryDao.markRevertedAfter(
                    campaignKey = key.value,
                    cutoffGameDay = incomingDay,
                )
                relationshipDao.markRevertedAfter(
                    campaignKey = key.value,
                    cutoffGameDay = incomingDay,
                )
                pendingCommandDao.markRevertedAfter(
                    campaignKey = key.value,
                    cutoffGameDay = incomingDay,
                )
                pendingChoiceDao?.markRevertedAfter(
                    campaignKey = key.value,
                    cutoffGameDay = incomingDay,
                )
                pendingCommandDao.reopenAppliedAfter(key.value, incomingDay)
                pendingChoiceDao?.reopenResolvedAfter(key.value, incomingDay)
                bondEvidenceDao?.markRevertedAfter(key.value, incomingDay)
                socialBondDao?.rewindTo(key.value, incomingDay)
                familyEvidenceDao?.markRevertedAfter(key.value, incomingDay)
                organizationEvidenceDao?.markRevertedAfter(key.value, incomingDay)
                heroDirectoryDao?.markRevertedAfter(key.value, incomingDay)
                heroIdentityDao?.markRevertedAfter(key.value, incomingDay)
                nativeOutgoingBaselineDao?.markRevertedAfter(key.value, incomingDay)
                rewindMs = nanosToMs(nanoTime() - rewindStartNs)
            }

            val nextSocialGameDay = when {
                existing == null -> incomingDay
                isRewind -> minOf(existing.lastSocialGameDay, incomingDay)
                else -> existing.lastSocialGameDay
            }
            val nextDecayMonthIndex = when {
                existing == null -> incomingMonthIndex
                isRewind -> minOf(existing.lastDecayMonthIndex, incomingMonthIndex)
                else -> existing.lastDecayMonthIndex
            }

            val upsertStartNs = nanoTime()
            campaignDao.upsert(
                CampaignEntity(
                    campaignKey = key.value,
                    playerId = request.campaign.playerId.value,
                    scenarioId = request.campaign.scenarioId.value,
                    playerName = request.campaign.playerName,
                    birthYear = request.campaign.birthYear,
                    branchId = request.campaign.branchId,
                    lastSeenYear = request.currentDate.year,
                    lastSeenMonth = request.currentDate.month,
                    lastSeenDay = request.currentDate.day,
                    lastSeenGameDay = incomingDay,
                    lastSocialGameDay = nextSocialGameDay,
                    lastDecayMonthIndex = nextDecayMonthIndex,
                    historicalSeeded = if (isRewind) false else (existing?.historicalSeeded ?: false),
                ),
            )
            if (epoch != null) {
                val dao = bridgeSessionDao ?: run {
                    log.warn(
                        DiagLog.line(
                            "session_sync_conflict",
                            "reason" to "session_required",
                            "campaignKey" to key.value,
                            "requestedEpoch" to epoch,
                        ),
                    )
                    throw BridgeSessionConflict("session_required")
                }
                dao.upsert(BridgeSessionEntity(
                    epoch = epoch,
                    campaignKey = key.value,
                    rewoundFromDay = rewoundFromDay,
                    serverVersion = serverVersion,
                ))
            }
            committedAudit = if (rewoundFromDay != null) {
                DiagLog.line(
                        "session_rewind",
                        "campaignKey" to key.value,
                        "epoch" to epoch,
                        "rewoundFromDay" to rewoundFromDay,
                        "incomingDay" to incomingDay,
                        "incomingMonthIndex" to incomingMonthIndex,
                        "playerId" to request.campaign.playerId.value,
                        "scenarioId" to request.campaign.scenarioId.value,
                )
            } else {
                val mode = when {
                    existing == null -> "new_campaign"
                    incomingDay == existing.lastSeenGameDay -> "save_reload"
                    else -> "resumed"
                }
                DiagLog.line(
                        "session_sync",
                        "campaignKey" to key.value,
                        "epoch" to epoch,
                        "mode" to mode,
                        "previousDay" to existing?.lastSeenGameDay,
                        "incomingDay" to incomingDay,
                        "playerId" to request.campaign.playerId.value,
                        "scenarioId" to request.campaign.scenarioId.value,
                )
            }
            upsertMs = nanosToMs(nanoTime() - upsertStartNs)
            ServerSyncSessionResponse(key, rewoundFromDay, serverVersion, epoch)
        }
        val totalMs = nanosToMs(nanoTime() - syncStartNs)
        if (totalMs >= slowSyncThresholdMs) {
            slowLog(
                SessionSyncLatency(
                    campaignKey = key.value,
                    gameDay = incomingDay,
                    isRewind = isRewind,
                    rewindMs = rewindMs,
                    upsertMs = upsertMs,
                    totalMs = totalMs,
                ).formatSlowLog(),
            )
        }
        return response
    }

    suspend fun getServerStatus(): ServerStatusDto {
        val key = activeCampaignKey.get() ?: bridgeSessionDao?.active()?.campaignKey?.let(::CampaignKey)
        return statusForCampaign(key, includeMemoryCount = true)
    }

    /** The current transaction already validated this session. Journal and Crush only use campaign and date. */
    internal suspend fun getServerStatus(session: BridgeSessionEntity): ServerStatusDto {
        val key = activeCampaignKey.get() ?: session.campaignKey.takeIf { bridgeSessionDao != null }?.let(::CampaignKey)
        return statusForCampaign(key, includeMemoryCount = false)
    }

    private suspend fun statusForCampaign(key: CampaignKey?, includeMemoryCount: Boolean): ServerStatusDto {
        if (key == null) return ServerStatusDto(online = true)
        val campaign = campaignDao.findByKey(key.value)
            ?: return ServerStatusDto(online = true, activeCampaignKey = key)
        val activeMemories = if (includeMemoryCount) memoryDao.countActiveByCampaign(key.value) else 0L

        return ServerStatusDto(
            online = true,
            activeCampaign = CampaignRef(
                playerId = HeroId(campaign.playerId),
                scenarioId = ScenarioId(campaign.scenarioId),
                playerName = campaign.playerName,
                birthYear = campaign.birthYear,
                branchId = campaign.branchId,
            ),
            activeCampaignKey = key,
            lastGameDate = GameDate(
                year = campaign.lastSeenYear,
                month = campaign.lastSeenMonth,
                day = campaign.lastSeenDay,
            ),
            activeMemoryCount = activeMemories,
        )
    }
}
