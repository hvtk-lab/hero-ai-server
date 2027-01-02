package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.BondRepairStatus
import io.github.hvtklab.heroai.contract.command.BridgeAckCommandsRequest
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.server.infra.database.dao.RelationshipDao
import io.github.hvtklab.heroai.server.infra.database.dao.SocialBondDao
import io.github.hvtklab.heroai.contract.command.ServerCommandBatchResponse
import io.github.hvtklab.heroai.contract.common.id.CampaignKey
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.social.model.HeroPair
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
    private val socialBonds: SocialBondDao? = null,
    private val relationships: RelationshipDao? = null,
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
        if (sessionEpoch != null) {
            bridgeSessionDao.requireSession(sessionEpoch, campaignKey.value, log)
        } else {
            bridgeSessionDao.requireNoActiveSession(campaignKey.value, "command_poll_conflict", log)
        }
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
        val committedOutcomes = mutableListOf<String>()
        return transactionRunner.inTransaction(afterCommit = { count ->
            committedOutcomes.forEach { log.info(it) }
            if (count > 0) {
                log.info(DiagLog.line(
                    "command_ack_committed", "campaignKey" to request.campaignKey.value,
                    "acknowledged" to count, "appliedGameDay" to request.appliedGameDay,
                ))
            }
        }) {
            val epoch = request.sessionEpoch
            if (epoch != null) {
                bridgeSessionDao.requireSession(epoch, request.campaignKey.value, log)
                if (request.appliedGameDay == null) {
                    log.warn(
                        DiagLog.line(
                            "command_ack_rejected",
                            "reason" to "missing_applied_game_day",
                            "campaignKey" to request.campaignKey.value,
                            "sessionEpoch" to epoch,
                            "commandCount" to request.commandIds.size,
                        ),
                    )
                    throw BridgeSessionConflict("missing_applied_game_day")
                }
            } else {
                bridgeSessionDao.requireNoActiveSession(request.campaignKey.value, "command_ack_conflict", log)
            }
            val repairById = request.repairResults.orEmpty().groupBy { it.commandId.value }
            if (log.isDebugEnabled) {
                for (result in request.repairResults.orEmpty()) {
                    val pair = HeroPair.of(result.pair.heroA, result.pair.heroB)
                    log.debug(repairAudit(request.campaignKey.value, result.commandId, pair, "received", result.reason ?: result.status.name))
                }
            }
            if (request.commandIds.isEmpty()) return@inTransaction 0
            val key = request.campaignKey.value
            val pending = pendingCommandDao.findUnacked(key).associateBy { it.commandId }
            val ackableIds = request.commandIds.distinct().filter { id ->
                val row = pending[id.value] ?: return@filter false
                val cmd = decodeStoredCommand(row.payloadJson) as? RevokeRelationCommand ?: return@filter true
                fun rejected(reason: String): Boolean {
                    committedOutcomes += repairAudit(key, id, cmd.pair, "rejected", reason)
                    return false
                }
                val day = request.appliedGameDay ?: return@filter rejected("missing_applied_game_day")
                val proof = repairById[id.value]?.singleOrNull() ?: return@filter rejected("missing_or_duplicate_proof")
                if (day < row.gameDay || proof.pair != cmd.pair) return@filter rejected("day_or_pair_mismatch")
                val repair = storedRepair(row.payloadJson)
                when (proof.status) {
                    BondRepairStatus.INCOMPLETE -> rejected(proof.reason ?: "incomplete")
                    BondRepairStatus.SKIPPED_PROTECTED, BondRepairStatus.SUPERSEDED -> {
                        if (repair != null && proof.status == BondRepairStatus.SKIPPED_PROTECTED) {
                            pendingCommandDao.recordRefusal(key, row.id, refusedRepair(row.payloadJson))
                        }
                        committedOutcomes += repairAudit(key, id, cmd.pair, "rejected", proof.reason ?: proof.status.name)
                        true
                    }
                    BondRepairStatus.APPLIED, BondRepairStatus.ALREADY_APPLIED -> {
                        if (cmd.restoredLevelAToB != proof.restoredLevelAToB ||
                            cmd.restoredLevelBToA != proof.restoredLevelBToA) return@filter rejected("restored_level_mismatch")
                        var verified = true
                        if (repair != null) {
                            if (repair.bond != cmd.relation) return@filter rejected("bond_mismatch")
                            verified = repair.finish(
                                key, cmd.pair, day, checkNotNull(socialBonds), checkNotNull(relationships),
                            )
                            if (!verified) {
                                log.warn(
                                    DiagLog.line(
                                        "bond_repair_stale_ack",
                                        "campaignKey" to key,
                                        "commandId" to id.value,
                                        "pair" to "${cmd.pair.heroA.value}:${cmd.pair.heroB.value}",
                                        "bond" to cmd.relation.name,
                                        "expectedEpisodes" to repair.episodeIds.joinToString(","),
                                    ),
                                )
                            }
                        }
                        committedOutcomes += if (verified) {
                            repairAudit(key, id, cmd.pair, "verified", proof.reason ?: proof.status.name)
                        } else {
                            repairAudit(key, id, cmd.pair, "rejected", "stale_episodes")
                        }
                        true
                    }
                }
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

    private fun repairAudit(key: String, id: CommandId, pair: HeroPair, outcome: String, reason: String): String =
        DiagLog.line(
            "bond_repair_ack", "campaignKey" to key, "commandId" to id.value,
            "pair" to "${pair.heroA.value}:${pair.heroB.value}", "outcome" to outcome, "reason" to reason,
        )
}
