package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.session.ContractProtocol
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

class ScenarioProofStoreTest {
    @Test
    fun rollbackRetryReplayAndEpochChangeRespectCommittedProof() = runBlocking {
        val directory = Files.createTempDirectory("scenario-proof-test").toFile()
        val db = openHeroAiDatabase(directory.resolve("memory.db").absolutePath)
        try {
            val proofs = ScenarioProofStore()
            val room = RoomTransactionRunner(db)
            var fail = false
            val tx = object : TransactionRunner {
                override suspend fun <T> inTransaction(afterCommit: (T) -> Unit, block: suspend () -> T): T =
                    room.inTransaction(afterCommit) {
                        val result = block()
                        check(!fail) { "Injected failure after the receipt write" }
                        result
                    }
            }
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), room,
                bridgeSessionDao = db.bridgeSessionDao(), onCampaignReset = { proofs.clear() },
            )
            val processor = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(), DailySocialProcessor(), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(), familyEvidenceDao = db.familyEvidenceDao(),
                scenarioProofs = proofs,
            )
            val date = GameDate(190, 3, 1)
            val player = HeroId("player")
            val request = BridgeSyncSessionRequest(
                schemaVersion = ContractProtocol.VERSION,
                campaign = CampaignRef(player, ScenarioId("S10102"), "Player", 155),
                currentDate = date, playerHero = HeroRef(player, "Player"), sessionEpoch = 1L,
            )
            val key = session.syncSession(request).campaignKey
            val first = BridgeSendEventsRequest(
                campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                events = listOf(DayTickEvent(date, emptyList(), scenarioProfile = CaoTestData.verifiedCaoProfile())),
            )
            processor.process(first)
            val initial = assertNotNull(proofs.forCampaign(key.value))
            assertEquals(initial.profile, proofs.profileFor(key.value, 1L, date.gameDay))
            assertNull(proofs.profileFor(key.value, 2L, date.gameDay))
            assertNull(proofs.profileFor(key.value, null, date.gameDay))
            assertNull(proofs.profileFor(key.value, 1L, date.gameDay - 1))
            val second = first.copy(
                batchSequence = 2L,
                events = listOf(DayTickEvent(date.copy(day = 2), emptyList())),
            )
            fail = true
            assertFailsWith<IllegalStateException> { processor.process(second) }
            assertEquals(initial, proofs.forCampaign(key.value))
            assertEquals(1L, db.bridgeSessionDao().active()?.batchSequence)
            fail = false

            assertFailsWith<BridgeSessionConflict> {
                processor.process(second.copy(sessionEpoch = null, batchSequence = null))
            }
            assertEquals(initial, proofs.forCampaign(key.value))
            assertEquals(1L, db.bridgeSessionDao().active()?.batchSequence)

            session.syncSession(request)
            processor.process(first)
            assertEquals(initial, proofs.forCampaign(key.value))
            processor.process(second)
            assertNull(proofs.forCampaign(key.value))
            assertEquals(2L, db.bridgeSessionDao().active()?.batchSequence)
            assertFailsWith<BridgeSessionConflict> {
                processor.process(first.copy(sessionEpoch = null, batchSequence = null))
            }
            assertNull(proofs.forCampaign(key.value))
            processor.process(first.copy(batchSequence = 3L))
            assertNotNull(proofs.forCampaign(key.value))
            session.syncSession(request.copy(sessionEpoch = 2L))
            assertNull(proofs.forCampaign(key.value))
            processor.process(first.copy(sessionEpoch = 2L))
            assertNotNull(proofs.forCampaign(key.value))
            val otherKey = session.syncSession(
                request.copy(campaign = request.campaign.copy(scenarioId = ScenarioId("other")), sessionEpoch = 3L),
            ).campaignKey
            assertNull(proofs.forCampaign(key.value))
            assertNull(proofs.forCampaign(otherKey.value))
        } finally {
            db.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun laterWriterCannotEnterWhileEarlierCommitCallbackPublishes() = runBlocking {
        val directory = Files.createTempDirectory("scenario-proof-writers").toFile()
        val db = openHeroAiDatabase(directory.resolve("memory.db").absolutePath)
        val release = CountDownLatch(1)
        try {
            val tx = RoomTransactionRunner(db)
            val callbackStarted = CompletableDeferred<Unit>()
            val published = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val secondEntered = CompletableDeferred<Unit>()
            val first = async(Dispatchers.IO) {
                tx.inTransaction(afterCommit = {
                    callbackStarted.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                    published.complete(Unit)
                }) { Unit }
            }
            callbackStarted.await()
            val second = async(Dispatchers.IO) {
                secondStarted.complete(Unit)
                tx.inTransaction {
                    secondEntered.complete(Unit)
                    assertTrue(published.isCompleted)
                }
            }
            try {
                secondStarted.await()
                assertNull(withTimeoutOrNull(150) { secondEntered.await() })
            } finally {
                release.countDown()
            }
            first.await()
            second.await()
        } finally {
            release.countDown()
            db.close()
            directory.deleteRecursively()
        }
    }
}
