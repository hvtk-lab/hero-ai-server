package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.BondRepairResult
import io.github.hvtklab.heroai.contract.command.BondRepairStatus
import io.github.hvtklab.heroai.contract.command.BridgeAckCommandsRequest
import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.CampaignKey
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class CommandAckQueueTest {
    @Test
    fun pollIsIdempotentUntilExplicitAckAndAckIsIdempotent() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-ack-test").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)

        try {
            val queue = CommandQueueService(
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = RoomTransactionRunner(db),
            )
            val key = CampaignKey("camp_01")
            val cmd1 = AdjustRelationMetricsCommand(
                commandId = CommandId("cmd-1"),
                pair = HeroPair.of(HeroId("hero_a"), HeroId("hero_b")),
                delta = RelationMetrics(favor = 5),
            )
            val cmd2 = AdjustRelationMetricsCommand(
                commandId = CommandId("cmd-2"),
                pair = HeroPair.of(HeroId("hero_a"), HeroId("hero_c")),
                delta = RelationMetrics(favor = 3),
            )

            queue.enqueue(key, gameDay = 100, commands = listOf(cmd1, cmd2))

            assertEquals(2, queue.poll(key).commands.size)
            assertEquals(2, queue.poll(key).commands.size)

            val acked1 = queue.ack(BridgeAckCommandsRequest(campaignKey = key, commandIds = listOf(CommandId("cmd-1"))))
            assertEquals(1, acked1)

            val afterPartialAck = queue.poll(key)
            assertEquals(1, afterPartialAck.commands.size)
            assertEquals(CommandId("cmd-2"), afterPartialAck.commands.single().commandId)

            assertEquals(0, queue.ack(BridgeAckCommandsRequest(campaignKey = key, commandIds = listOf(CommandId("cmd-1")))))
            assertEquals(0, queue.ack(BridgeAckCommandsRequest(campaignKey = key, commandIds = emptyList())))

            assertEquals(1, queue.ack(BridgeAckCommandsRequest(campaignKey = key, commandIds = listOf(CommandId("cmd-2")))))
            assertTrue(queue.poll(key).commands.isEmpty())
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun t07_t08_repairResultsKeepIncompletePendingAndAckTerminalOutcomes() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-ack-repair-test").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)
        try {
            val queue = CommandQueueService(db.pendingCommandDao(), RoomTransactionRunner(db))
            val key = CampaignKey("camp_repair")
            val pair = HeroPair.of(HeroId("a"), HeroId("b"))
            val cmdInc = RevokeRelationCommand(CommandId("rev-inc"), pair, BondType.SWORN_BOND, RelationLevel.BEST_FRIEND, RelationLevel.GOOD_FRIEND)
            val cmdApp = RevokeRelationCommand(CommandId("rev-app"), pair, BondType.SWORN_BOND)
            val cmdSkip = RevokeRelationCommand(CommandId("rev-skip"), pair, BondType.LOVER)
            queue.enqueue(key, 100, listOf(cmdInc, cmdApp, cmdSkip))

            val wrong = BondRepairResult(cmdInc.commandId, pair, BondRepairStatus.APPLIED,
                restoredLevelAToB = RelationLevel.GOOD_FRIEND, restoredLevelBToA = RelationLevel.BEST_FRIEND)
            for (results in listOf(emptyList(), listOf(wrong), listOf(wrong, wrong))) {
                assertEquals(0, queue.ack(BridgeAckCommandsRequest(
                    campaignKey = key, commandIds = listOf(cmdInc.commandId), appliedGameDay = 100,
                    repairResults = results,
                )))
            }
            val acked = queue.ack(
                BridgeAckCommandsRequest(
                    campaignKey = key,
                    commandIds = listOf(cmdInc.commandId, cmdApp.commandId, cmdSkip.commandId),
                    appliedGameDay = 100,
                    repairResults = listOf(
                        BondRepairResult(cmdInc.commandId, pair, BondRepairStatus.INCOMPLETE, reason = "bond_still_present"),
                        BondRepairResult(cmdApp.commandId, pair, BondRepairStatus.APPLIED),
                        BondRepairResult(cmdSkip.commandId, pair, BondRepairStatus.SKIPPED_PROTECTED, reason = "shared_child_protected"),
                    ),
                ),
            )
            assertEquals(2, acked)
            assertEquals(listOf(cmdInc.commandId), queue.poll(key).commands.map { it.commandId })
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
