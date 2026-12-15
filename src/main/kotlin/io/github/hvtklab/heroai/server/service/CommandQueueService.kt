package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.BridgeAckCommandsRequest
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.command.ServerCommandBatchResponse
import io.github.hvtklab.heroai.contract.common.id.CampaignKey
import io.github.hvtklab.heroai.server.infra.database.dao.PendingCommandDao
import io.github.hvtklab.heroai.server.infra.database.dao.BridgeSessionDao
import io.github.hvtklab.heroai.server.infra.database.dao.CampaignDao
import io.github.hvtklab.heroai.server.infra.database.entity.PendingCommandEntity

class CommandQueueService(
    private val pendingCommandDao: PendingCommandDao,
    private val transactionRunner: TransactionRunner,
    private val bridgeSessionDao: BridgeSessionDao? = null,
    private val campaignDao: CampaignDao? = null,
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
        sessionEpoch?.let { bridgeSessionDao.requireSession(it, campaignKey.value) }
        val commands = pendingCommandDao.findUnacked(campaignKey.value).map { row ->
            ContractJson.decodeFromString<ServerCommand>(row.payloadJson)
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
                bridgeSessionDao.requireSession(it, request.campaignKey.value)
                if (request.appliedGameDay == null) throw BridgeSessionConflict("missing_applied_game_day")
            }
            if (request.commandIds.isEmpty()) return@inTransaction 0
            val count = pendingCommandDao.markAcked(
                campaignKey = request.campaignKey.value,
                commandIds = request.commandIds.map { it.value },
                appliedGameDay = request.appliedGameDay,
            )
            val day = request.appliedGameDay
            if (day != null && count > 0) campaignDao?.advanceGameDay(request.campaignKey.value, day)
            count
        }
    }
}
