package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.BondRepairStatus
import io.github.hvtklab.heroai.contract.command.BridgeAckCommandsRequest
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.command.ServerCommandBatchResponse
import io.github.hvtklab.heroai.contract.common.id.CampaignKey
import io.github.hvtklab.heroai.server.infra.database.dao.PendingCommandDao
import io.github.hvtklab.heroai.server.infra.database.dao.BridgeSessionDao
import io.github.hvtklab.heroai.server.infra.database.dao.CampaignDao
import io.github.hvtklab.heroai.server.infra.database.entity.PendingCommandEntity
import io.github.hvtklab.heroai.server.logging.DiagLog
import org.slf4j.Logger

class CommandQueueService(
    private val pendingCommandDao: PendingCommandDao,
    private val transactionRunner: TransactionRunner,
    private val bridgeSessionDao: BridgeSessionDao? = null,
    private val campaignDao: CampaignDao? = null,
    private val log: Logger = DiagLog.bridge,
) {
    /**
     * Complexity: Time `O(C * log K)`, Space `O(C)` where `C = commands.size`, `K = queued rows`.
     */
    suspend fun enqueue(
        campaignKey: CampaignKey,
        gameDay: Int,
        commands: List<ServerCommand>,
    ) {
        if (commands.isEmpty()) return

        val entities = commands.map { command ->
            PendingCommandEntity(
                commandId = command.commandId.value,
                campaignKey = campaignKey.value,
                gameDay = gameDay,
                payloadJson = ContractJson.encodeToString<ServerCommand>(command),
            )
        }
        transactionRunner.inTransaction {
            pendingCommandDao.insertAll(entities)
        }
    }

    /**
     * Complexity: Time `O(log Q + U log U)`, Space `O(U)` where `U` = unacked commands returned for the campaign.
     */
    suspend fun poll(campaignKey: CampaignKey, sessionEpoch: Long? = null): ServerCommandBatchResponse =
        transactionRunner.inTransaction {
        sessionEpoch?.let { bridgeSessionDao.requireSession(it, campaignKey.value, log) }
        val commands = pendingCommandDao.findUnacked(campaignKey.value).map { row ->
            decodeStoredCommand(row.payloadJson)
        }

        ServerCommandBatchResponse(
            campaignKey = campaignKey,
            commands = commands,
        )
    }

    /**
     * Complexity: Time `O(A * log Q)`, Space `O(A)` where `A = request.commandIds.size`.
     */
    suspend fun ack(request: BridgeAckCommandsRequest): Int {
        return transactionRunner.inTransaction {
            request.sessionEpoch?.let {
                bridgeSessionDao.requireSession(it, request.campaignKey.value, log)
                if (request.appliedGameDay == null) {
                    log.warn(
                        DiagLog.line(
                            "command_ack_rejected",
                            "reason" to "missing_applied_game_day",
                            "campaignKey" to request.campaignKey.value,
                            "sessionEpoch" to it,
                            "commandCount" to request.commandIds.size,
                        ),
                    )
                    throw BridgeSessionConflict("missing_applied_game_day")
                }
            }
            val repairById = request.repairResults.orEmpty().associateBy { it.commandId.value }
            for (result in request.repairResults.orEmpty()) {
                log.info(
                    DiagLog.line(
                        "bond_repair_ack",
                        "campaignKey" to request.campaignKey.value,
                        "commandId" to result.commandId.value,
                        "pair" to "${result.pair.heroA.value}:${result.pair.heroB.value}",
                        "status" to result.status.name,
                        "restoredLevelAToB" to (result.restoredLevelAToB?.name ?: "NONE"),
                        "restoredLevelBToA" to (result.restoredLevelBToA?.name ?: "NONE"),
                        "reason" to (result.reason ?: "ok"),
                    ),
                )
            }
            // Keep INCOMPLETE repair commands unacked so Bridge/Server retry safely (T07).
            val ackableIds = request.commandIds.filter { id ->
                repairById[id.value]?.status != BondRepairStatus.INCOMPLETE
            }
            if (ackableIds.isEmpty()) return@inTransaction 0
            val count = pendingCommandDao.markAcked(
                campaignKey = request.campaignKey.value,
                commandIds = ackableIds.map { it.value },
                appliedGameDay = request.appliedGameDay,
            )
            if (count < request.commandIds.size) {
                log.warn(
                    DiagLog.line(
                        "command_ack_incomplete",
                        "campaignKey" to request.campaignKey.value,
                        "requested" to request.commandIds.size,
                        "acked" to count,
                        "appliedGameDay" to request.appliedGameDay,
                        "sessionEpoch" to request.sessionEpoch,
                        "commandIds" to request.commandIds.joinToString(",") { it.value },
                    ),
                )
            }
            val day = request.appliedGameDay
            if (day != null && count > 0) campaignDao?.advanceGameDay(request.campaignKey.value, day)
            count
        }
    }
}
