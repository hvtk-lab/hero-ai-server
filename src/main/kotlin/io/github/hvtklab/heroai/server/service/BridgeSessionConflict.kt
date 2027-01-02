package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.server.infra.database.dao.BridgeSessionDao
import io.github.hvtklab.heroai.server.infra.database.entity.BridgeSessionEntity
import io.github.hvtklab.heroai.server.logging.DiagLog
import org.slf4j.Logger

class BridgeSessionConflict(
    val reason: String,
    val currentEpoch: Long? = null,
) : RuntimeException(reason)

internal suspend fun BridgeSessionDao?.requireSession(
    epoch: Long,
    campaignKey: String,
    log: Logger = DiagLog.session,
): BridgeSessionEntity {
    val active = this?.active() ?: run {
        log.warn(
            DiagLog.line(
                "session_conflict",
                "reason" to "session_required",
                "campaignKey" to campaignKey,
                "requestedEpoch" to epoch,
            ),
        )
        throw BridgeSessionConflict("session_required")
    }
    if (active.epoch != epoch || active.campaignKey != campaignKey) {
        log.warn(
            DiagLog.line(
                "session_conflict",
                "reason" to "stale_session",
                "campaignKey" to campaignKey,
                "requestedEpoch" to epoch,
                "activeCampaignKey" to active.campaignKey,
                "activeEpoch" to active.epoch,
            ),
        )
        throw BridgeSessionConflict("stale_session", active.epoch)
    }
    return active
}

internal suspend fun BridgeSessionDao?.requireNoActiveSession(
    campaignKey: String,
    eventName: String,
    log: Logger = DiagLog.session,
) {
    val active = this?.active() ?: return
    log.warn(
        DiagLog.line(
            eventName,
            "reason" to "session_required",
            "campaignKey" to campaignKey,
            "activeCampaignKey" to active.campaignKey,
            "activeEpoch" to active.epoch,
        ),
    )
    throw BridgeSessionConflict("session_required", active.epoch)
}
