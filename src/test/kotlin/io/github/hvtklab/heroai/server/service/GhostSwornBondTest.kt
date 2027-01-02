package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.BridgeAckCommandsRequest
import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.session.ContractProtocol
import io.github.hvtklab.heroai.contract.social.journal.ReasonCode
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationLevel
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class GhostSwornBondTest {
    @Test
    fun bilateralAbsenceEndsSwornBondAfterAckDespiteUnchangedBloodFeud() = runTest { verifySeverance(emptySet()) }

    @Test
    fun severanceWithBothDirectionsUnreadable() = runTest { verifySeverance(setOf(HeroId("a"), HeroId("b")), reopenAfterRollback = true) }

    @Test
    fun severanceWithEitherDirectionUnreadable() = runTest {
        verifySeverance(setOf(HeroId("a")), reverseRoster = true)
        verifySeverance(setOf(HeroId("b")))
    }

    private suspend fun verifySeverance(
        missing: Set<HeroId>,
        reverseRoster: Boolean = false,
        reopenAfterRollback: Boolean = false,
    ) {
        val directory = Files.createTempDirectory("ghost-sworn-bond").toFile()
        val path = directory.resolve("memory.db").absolutePath
        var db = openHeroAiDatabase(path)
        try {
            val tx = RoomTransactionRunner(db)
            fun newSession() = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), RoomTransactionRunner(db),
                bridgeSessionDao = db.bridgeSessionDao(), socialBondDao = db.socialBondDao(),
                bondEvidenceDao = db.bondEvidenceDao(), nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
            )
            var session = newSession()
            var commandNumber = 0
            val nextId = { CommandId("ghost-${++commandNumber}") }
            var failAfterReceipt = false
            fun newProcessor(): GameEventProcessor {
                val room = RoomTransactionRunner(db)
                val writer = object : TransactionRunner {
                    override suspend fun <T> inTransaction(afterCommit: (T) -> Unit, block: suspend () -> T): T =
                        room.inTransaction(afterCommit) {
                            val result = block()
                            check(!failAfterReceipt) { "Injected rollback after severance and receipt" }
                            result
                        }
                }
                return GameEventProcessor(
                    db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                    BattleBondProcessor(random = Random(2), nextCommandId = nextId),
                    DailySocialProcessor(random = Random(2), nextCommandId = nextId), MonthlyDecayProcessor(nextId), writer,
                    nextCommandId = nextId, bridgeSessionDao = db.bridgeSessionDao(), socialBondDao = db.socialBondDao(),
                    bondEvidenceDao = db.bondEvidenceDao(), nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
                )
            }
            var processor = newProcessor()
            val queue = CommandQueueService(db.pendingCommandDao(), tx, db.bridgeSessionDao(), db.campaignDao())
            fun overview() = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), RoomTransactionRunner(db),
                socialBondDao = db.socialBondDao(),
            )
            val player = HeroId("player")
            val pair = HeroPair(HeroId("a"), HeroId("b"))
            val date = GameDate(190, 3, 1)
            val sync = BridgeSyncSessionRequest(
                schemaVersion = ContractProtocol.VERSION,
                campaign = CampaignRef(player, ScenarioId("ghost"), "Player", 151),
                currentDate = date, playerHero = HeroRef(player, "Player"), sessionEpoch = 1,
            )
            val key = session.syncSession(sync).campaignKey
            fun observation(owner: HeroId, target: HeroId, sworn: Boolean, unreadable: Set<HeroId>) = HeroSnapshot(
                owner, owner.value, nativeSocial = NativeSocialSnapshot(
                    outgoingLevels = if (owner in unreadable) null else mapOf(target to NativeRelationLevel(RelationLevel.BLOOD_FEUD)),
                    bonds = NativeBondSnapshot(
                        sworn = if (sworn) setOf(target) else emptySet(),
                        romance = emptyMap(), spouse = emptySet(),
                    ),
                ),
            )
            fun batch(day: Int, sworn: Boolean, unreadable: Set<HeroId> = emptySet()) = BridgeSendEventsRequest(
                campaignKey = key, sessionEpoch = 1, batchSequence = day.toLong(),
                events = listOf(DayTickEvent(date.copy(day = day), listOf(
                    HeroSnapshot(player, "Player"), observation(pair.heroA, pair.heroB, sworn, unreadable),
                    observation(pair.heroB, pair.heroA, sworn, unreadable),
                ).let { if (reverseRoster) it.reversed() else it })),
            )
            processor.process(batch(1, sworn = true))
            val baseline = db.nativeOutgoingBaselineDao().findActiveByCampaign(key.value)
            assertEquals(listOf(RelationLevel.BLOOD_FEUD.tier, RelationLevel.BLOOD_FEUD.tier), baseline.map { it.lastObservedTier })
            assertEquals(SocialBondStatus.ACTIVE, db.socialBondDao().findAllByCampaign(key.value).single().status)

            val pending = SetRelationCommand(nextId(), pair, BondType.SWORN_BOND)
            queue.enqueue(key, date.gameDay, listOf(pending))
            processor.process(batch(2, sworn = false))
            assertEquals(SocialBondStatus.ACTIVE, db.socialBondDao().findAllByCampaign(key.value).single().status)
            val commandsBeforeAck = queue.poll(key, 1).commands
            assertEquals(listOf(pending), commandsBeforeAck)
            assertEquals(1, queue.ack(BridgeAckCommandsRequest(
                campaignKey = key, commandIds = listOf(pending.commandId), sessionEpoch = 1,
                appliedGameDay = date.copy(day = 2).gameDay,
            )))

            if (missing.isNotEmpty()) {
                val severance = batch(3, sworn = false, unreadable = missing)
                if (reopenAfterRollback) {
                    failAfterReceipt = true
                    assertFailsWith<IllegalStateException> { processor.process(severance) }
                    failAfterReceipt = false
                    assertEquals(2L, db.bridgeSessionDao().active()?.batchSequence)
                    assertEquals(SocialBondStatus.ACTIVE, db.socialBondDao().findAllByCampaign(key.value).single().status)
                    assertEquals(baseline, db.nativeOutgoingBaselineDao().findActiveByCampaign(key.value))
                }
                processor.process(severance)
                val row = assertNotNull(db.relationshipDao().findActivePair(key.value, "a", "b"))
                assertEquals(RelationStage.NONE, row.stageAToB)
                assertEquals(RelationStage.NONE, row.stageBToA)
                assertEquals(if (pair.heroA in missing) 1100 else -950, row.favor)
                assertEquals(if (pair.heroB in missing) 1100 else -950, row.favorBToA)
                assertEquals(2 - missing.size, db.nativeOutgoingBaselineDao().findActiveByCampaign(key.value).size)
                if (reopenAfterRollback) {
                    db.close()
                    db = openHeroAiDatabase(path)
                    session = newSession()
                    processor = newProcessor()
                }
            }
            val finalBatch = batch(if (missing.isEmpty()) 3 else 4, sworn = false)
            val receipt = processor.process(finalBatch)
            assertEquals(EventIngestionResult.Accepted(1, 0), receipt)
            assertEquals(receipt, processor.process(finalBatch))
            val outgoing = db.nativeOutgoingBaselineDao().findActiveByCampaign(key.value)
            val bond = db.socialBondDao().findAllByCampaign(key.value).single()
            val commandsAfterAck = CommandQueueService(
                db.pendingCommandDao(), RoomTransactionRunner(db), db.bridgeSessionDao(), db.campaignDao(),
            ).poll(key, 1).commands
            val choices = db.pendingChoiceDao().findActiveUnresolved(key.value)
            val durableReceipt = assertNotNull(db.bridgeSessionDao().active())
            val journal = overview().journal(key.value, 1, pair.heroA)
            if (System.getenv("HVTK_WORLD_CHARACTERIZATION") == "1") {
                val relationship = db.relationshipDao().findActivePair(key.value, pair.heroA.value, pair.heroB.value)
                println("CHARACTERIZATION outgoing=$outgoing")
                println("CHARACTERIZATION bond=$bond relationship=$relationship")
                println("CHARACTERIZATION receipt=${durableReceipt.batchSequence}:$receipt choices=$choices")
                println("CHARACTERIZATION unackedBefore=${ContractJson.encodeToString(commandsBeforeAck)}")
                println("CHARACTERIZATION unackedAfter=${ContractJson.encodeToString(commandsAfterAck)}")
                println("CHARACTERIZATION journal=${ContractJson.encodeToString(journal)}")
            }
            assertEquals(baseline.map { it.lastObservedTier }, outgoing.map { it.lastObservedTier })
            assertEquals(SocialBondStatus.ENDED, bond.status)
            assertTrue(commandsAfterAck.isEmpty())
            assertTrue(choices.isEmpty())
            assertEquals(finalBatch.batchSequence, durableReceipt.batchSequence)
            assertEquals(listOf(ReasonCode("BOND_ENDED")), journal.recentEvents.mapNotNull { it.primaryReason?.code })
            assertEquals(RelationLevel.BLOOD_FEUD, assertNotNull(journal.lookup).rows.single().score?.relationLevel)
            val restored = assertNotNull(db.relationshipDao().findActivePair(key.value, "a", "b"))
            assertEquals(-950, restored.favorBToA)
            val adjusted = restored.copy(gameDay = date.copy(day = 5).gameDay, favor = -850, favorBToA = -840)
            db.relationshipDao().upsertAll(listOf(adjusted))
            processor.process(batch(5, sworn = false).copy(batchSequence = checkNotNull(finalBatch.batchSequence) + 1))
            assertEquals(adjusted, db.relationshipDao().findActivePair(key.value, "a", "b"))

            if (reopenAfterRollback) {
                session.syncSession(sync.copy(sessionEpoch = 2, currentDate = date.copy(day = 2)))
                val rewound = assertNotNull(db.relationshipDao().findActivePair(key.value, "a", "b"))
                assertEquals(RelationStage.BROTHER, rewound.stageAToB)
                assertEquals(SocialBondStatus.ACTIVE, db.socialBondDao().findAllByCampaign(key.value).single().status)
                processor.process(batch(2, sworn = true).copy(sessionEpoch = 2, batchSequence = 1))
                assertEquals(1100, db.relationshipDao().findActivePair(key.value, "a", "b")?.favor)
                assertEquals(2, db.nativeOutgoingBaselineDao().findActiveByCampaign(key.value).size)

                val other = session.syncSession(sync.copy(
                    sessionEpoch = 3, campaign = sync.campaign.copy(scenarioId = ScenarioId("other-ghost")),
                )).campaignKey
                assertTrue(db.nativeOutgoingBaselineDao().findByCampaign(other.value).isEmpty())
                processor.process(batch(1, sworn = true).copy(campaignKey = other, sessionEpoch = 3))
                assertEquals(1100, db.relationshipDao().findActivePair(other.value, "a", "b")?.favor)
                assertEquals(2, db.nativeOutgoingBaselineDao().findActiveByCampaign(other.value).size)
            }
        } finally {
            db.close()
            directory.deleteRecursively()
        }
    }
}
