package io.github.hvtklab.heroai.server.service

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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class GhostSwornBondTest {
    @Test
    fun bilateralAbsenceEndsSwornBondAfterAckDespiteUnchangedBloodFeud() = runTest {
        val directory = Files.createTempDirectory("ghost-sworn-bond").toFile()
        val db = openHeroAiDatabase(directory.resolve("memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
            )
            var commandNumber = 0
            val nextId = { CommandId("ghost-${++commandNumber}") }
            val processor = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(2), nextCommandId = nextId),
                DailySocialProcessor(random = Random(2), nextCommandId = nextId), MonthlyDecayProcessor(nextId), tx,
                nextCommandId = nextId, bridgeSessionDao = db.bridgeSessionDao(), socialBondDao = db.socialBondDao(),
                bondEvidenceDao = db.bondEvidenceDao(), nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
            )
            val queue = CommandQueueService(db.pendingCommandDao(), tx, db.bridgeSessionDao(), db.campaignDao())
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                socialBondDao = db.socialBondDao(),
            )
            val player = HeroId("player")
            val pair = HeroPair(HeroId("a"), HeroId("b"))
            val date = GameDate(190, 3, 1)
            val key = session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("ghost"), "Player", 151),
                    currentDate = date, playerHero = HeroRef(player, "Player"), sessionEpoch = 1,
                ),
            ).campaignKey
            fun observation(owner: HeroId, target: HeroId, sworn: Boolean) = HeroSnapshot(
                owner, owner.value, nativeSocial = NativeSocialSnapshot(
                    outgoingLevels = mapOf(target to NativeRelationLevel(RelationLevel.BLOOD_FEUD)),
                    bonds = NativeBondSnapshot(
                        sworn = if (sworn) setOf(target) else emptySet(),
                        romance = emptyMap(), spouse = emptySet(),
                    ),
                ),
            )
            fun batch(day: Int, sworn: Boolean) = BridgeSendEventsRequest(
                campaignKey = key, sessionEpoch = 1, batchSequence = day.toLong(),
                events = listOf(DayTickEvent(date.copy(day = day), listOf(
                    HeroSnapshot(player, "Player"), observation(pair.heroA, pair.heroB, sworn),
                    observation(pair.heroB, pair.heroA, sworn),
                ))),
            )
            processor.process(batch(1, sworn = true))
            val baseline = db.nativeOutgoingBaselineDao().findActiveByCampaign(key.value)
            assertEquals(listOf(RelationLevel.BLOOD_FEUD.tier, RelationLevel.BLOOD_FEUD.tier), baseline.map { it.lastObservedTier })
            assertEquals(SocialBondStatus.ACTIVE, db.socialBondDao().findAllByCampaign(key.value).single().status)

            val pending = SetRelationCommand(nextId(), pair, BondType.SWORN_BOND)
            queue.enqueue(key, date.gameDay, listOf(pending))
            processor.process(batch(2, sworn = false))
            assertEquals(SocialBondStatus.ACTIVE, db.socialBondDao().findAllByCampaign(key.value).single().status)
            assertEquals(listOf(pending), queue.poll(key, 1).commands)
            assertEquals(1, queue.ack(BridgeAckCommandsRequest(
                campaignKey = key, commandIds = listOf(pending.commandId), sessionEpoch = 1,
                appliedGameDay = date.copy(day = 2).gameDay,
            )))

            val finalBatch = batch(3, sworn = false)
            val receipt = processor.process(finalBatch)
            assertEquals(EventIngestionResult.Accepted(1, 0), receipt)
            assertEquals(receipt, processor.process(finalBatch))
            assertEquals(baseline.map { it.lastObservedTier },
                db.nativeOutgoingBaselineDao().findActiveByCampaign(key.value).map { it.lastObservedTier })
            assertEquals(SocialBondStatus.ENDED, db.socialBondDao().findAllByCampaign(key.value).single().status)
            assertTrue(queue.poll(key, 1).commands.isEmpty())
            assertTrue(db.pendingChoiceDao().findActiveUnresolved(key.value).isEmpty())
            assertEquals(3L, db.bridgeSessionDao().active()?.batchSequence)
            val journal = overview.journal(key.value, 1, pair.heroA)
            assertEquals(1, journal.recentEvents.count { it.primaryReason?.code == ReasonCode("BOND_ENDED") })
            assertEquals(RelationLevel.BLOOD_FEUD, assertNotNull(journal.lookup).rows.single().score?.relationLevel)
        } finally {
            db.close()
            directory.deleteRecursively()
        }
    }
}
