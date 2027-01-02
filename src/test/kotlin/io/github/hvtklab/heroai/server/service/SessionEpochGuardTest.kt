package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.ServerCommand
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
import io.github.hvtklab.heroai.contract.social.lookup.LookupFactCode
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationLevel
import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.infra.database.HeroAiDatabase
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.entity.PendingChoiceEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PendingCommandEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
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

class SessionEpochGuardTest {
    private data class Harness(
        val tempDir: File,
        val db: HeroAiDatabase,
        val tx: RoomTransactionRunner,
        val proofs: ScenarioProofStore,
        val session: SessionService,
        val processor: GameEventProcessor,
        val overview: SocialOverviewService,
    ) : AutoCloseable {
        override fun close() {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    private fun openHarness(
        prefix: String,
        txWrapper: (RoomTransactionRunner) -> TransactionRunner = { it },
    ): Harness {
        val tempDir = Files.createTempDirectory(prefix).toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)
        val rawTx = RoomTransactionRunner(db)
        val tx = txWrapper(rawTx)
        val proofs = ScenarioProofStore()
        val session = SessionService(
            campaignDao = db.campaignDao(),
            memoryDao = db.memoryDao(),
            relationshipDao = db.relationshipDao(),
            pendingCommandDao = db.pendingCommandDao(),
            transactionRunner = tx,
            pendingChoiceDao = db.pendingChoiceDao(),
            bridgeSessionDao = db.bridgeSessionDao(),
            bondEvidenceDao = db.bondEvidenceDao(),
            socialBondDao = db.socialBondDao(),
            nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
            organizationEvidenceDao = db.organizationEvidenceDao(),
            heroDirectoryDao = db.heroDirectoryDao(),
            onCampaignReset = { proofs.clear() },
        )
        val processor = GameEventProcessor(
            campaignDao = db.campaignDao(),
            memoryDao = db.memoryDao(),
            relationshipDao = db.relationshipDao(),
            pendingCommandDao = db.pendingCommandDao(),
            battleBondProcessor = BattleBondProcessor(random = Random(1)),
            dailySocialProcessor = DailySocialProcessor(random = Random(1)),
            monthlyDecayProcessor = MonthlyDecayProcessor(),
            transactionRunner = tx,
            pendingChoiceDao = db.pendingChoiceDao(),
            bridgeSessionDao = db.bridgeSessionDao(),
            playerCrushDao = db.playerCrushDao(),
            bondEvidenceDao = db.bondEvidenceDao(),
            socialBondDao = db.socialBondDao(),
            nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
            organizationEvidenceDao = db.organizationEvidenceDao(),
            heroDirectoryDao = db.heroDirectoryDao(),
            scenarioProofs = proofs,
        )
        val overview = SocialOverviewService.fromDatabase(db, session, tx, proofs)
        return Harness(tempDir, db, rawTx, proofs, session, processor, overview)
    }

    private fun swornDayTick(
        date: GameDate,
        heroA: HeroId = HeroId("a"),
        heroB: HeroId = HeroId("b"),
        heroC: HeroId = HeroId("c"),
    ): DayTickEvent = DayTickEvent(
        date = date,
        scenarioProfile = NativeScenarioProfileSnapshot(
            profileId = "test-profile",
            heroCatalogueSha256 = "abc123",
        ),
        heroes = listOf(
            HeroSnapshot(
                heroId = heroA,
                name = "Player A",
                nativeSocial = NativeSocialSnapshot(
                    bonds = NativeBondSnapshot(sworn = setOf(heroB), romance = emptyMap(), spouse = emptySet()),
                    liveFamily = NativeFamilySnapshot(fathers = setOf(heroC)),
                    outgoingLevels = mapOf(heroB to NativeRelationLevel(RelationLevel.GOOD_FRIEND)),
                ),
            ),
            HeroSnapshot(
                heroId = heroB,
                name = "Partner B",
                nativeSocial = NativeSocialSnapshot(
                    bonds = NativeBondSnapshot(sworn = setOf(heroA), romance = emptyMap(), spouse = emptySet()),
                ),
            ),
            HeroSnapshot(heroId = heroC, name = "Father C"),
        ),
    )

    @Test
    fun r1_2_legacySyncSameDayEarlierLaterAndDifferentCampaignPreservesAllState() = runBlocking {
        openHarness("r1-2-guard").use { h ->
            val heroA = HeroId("a")
            val heroB = HeroId("b")
            val day14 = GameDate(190, 3, 14)
            val day15 = GameDate(190, 3, 15)
            val day16 = GameDate(190, 3, 16)
            val campaignA = CampaignRef(heroA, ScenarioId("test"), "Player A", 155)
            val campaignOther = CampaignRef(HeroId("other"), ScenarioId("other_scenario"), "Other", 160)

            val key = h.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = campaignA,
                    currentDate = day15,
                    playerHero = HeroRef(heroA, "Player A"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey

            val ack = h.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = key,
                    sessionEpoch = 1L,
                    batchSequence = 1L,
                    events = listOf(swornDayTick(day15)),
                ),
            )
            assertEquals(1, (ack as EventIngestionResult.Accepted).processedEvents)

            val cmd = AdjustRelationMetricsCommand(CommandId("cmd-keep"), HeroPair.of(heroA, heroB), RelationMetrics(favor = 5))
            h.db.pendingCommandDao().insertAll(
                listOf(
                    PendingCommandEntity(
                        commandId = cmd.commandId.value,
                        campaignKey = key.value,
                        gameDay = day15.gameDay,
                        payloadJson = ContractJson.encodeToString<ServerCommand>(cmd),
                    ),
                ),
            )
            h.db.pendingChoiceDao().upsertAll(
                listOf(
                    PendingChoiceEntity(
                        campaignKey = key.value,
                        commandId = "choice-keep",
                        gameDay = day15.gameDay,
                        payloadJson = """{"type":"keep"}""",
                    ),
                ),
            )

            // Snapshot every table + proof + journal before rogue legacy sync attempts.
            val campaignBefore = h.db.campaignDao().findByKey(key.value)
            val sessionBefore = h.db.bridgeSessionDao().active()
            val proofBefore = h.proofs.profileFor(key.value, 1L, day15.gameDay)
            assertNotNull(proofBefore)
            val familyBefore = h.db.familyEvidenceDao().snapshotAt(key.value, day15.gameDay)
            val bondEvidenceBefore = h.db.bondEvidenceDao().snapshotAt(key.value, day15.gameDay)
            val episodesBefore = h.db.socialBondDao().findAllByCampaign(key.value)
            val relationshipsBefore = h.db.relationshipDao().findActiveByCampaign(key.value)
            val baselinesBefore = h.db.nativeOutgoingBaselineDao().findByCampaign(key.value)
            val commandsBefore = h.db.pendingCommandDao().findUnacked(key.value)
            val choicesBefore = h.db.pendingChoiceDao().findActiveUnresolved(key.value)
            val journalBefore = h.overview.journal(key.value, 1L, heroA)

            // Attempt legacy sync (sessionEpoch = null) for equal, earlier, later days on same and different campaigns.
            val attempts = listOf(
                campaignA to day15,
                campaignA to day14,
                campaignA to day16,
                campaignOther to day15,
                campaignOther to day14,
                campaignOther to day16,
            )
            for ((ref, date) in attempts) {
                val conflict = assertFailsWith<BridgeSessionConflict> {
                    h.session.syncSession(
                        BridgeSyncSessionRequest(
                            schemaVersion = ContractProtocol.VERSION,
                            campaign = ref,
                            currentDate = date,
                            playerHero = HeroRef(ref.playerId, ref.playerName),
                            sessionEpoch = null,
                        ),
                    )
                }
                assertEquals("session_required", conflict.reason)
                assertEquals(1L, conflict.currentEpoch)
            }

            // Verify zero mutation across all tables, proof, and journal.
            assertEquals(campaignBefore, h.db.campaignDao().findByKey(key.value))
            assertEquals(sessionBefore, h.db.bridgeSessionDao().active())
            assertEquals(proofBefore, h.proofs.profileFor(key.value, 1L, day15.gameDay))
            assertEquals(familyBefore, h.db.familyEvidenceDao().snapshotAt(key.value, day15.gameDay))
            assertEquals(bondEvidenceBefore, h.db.bondEvidenceDao().snapshotAt(key.value, day15.gameDay))
            assertEquals(episodesBefore, h.db.socialBondDao().findAllByCampaign(key.value))
            assertEquals(relationshipsBefore, h.db.relationshipDao().findActiveByCampaign(key.value))
            assertEquals(baselinesBefore, h.db.nativeOutgoingBaselineDao().findByCampaign(key.value))
            assertEquals(commandsBefore, h.db.pendingCommandDao().findUnacked(key.value))
            assertEquals(choicesBefore, h.db.pendingChoiceDao().findActiveUnresolved(key.value))
            assertEquals(journalBefore, h.overview.journal(key.value, 1L, heroA))
        }
    }

    @Test
    fun r1_3_legacyAllowedBeforeEpochBlockedAfterUpgradeAndEpoch2Rewinds() = runBlocking {
        openHarness("r1-3-compat").use { h ->
            val heroA = HeroId("a")
            val day14 = GameDate(190, 3, 14)
            val day15 = GameDate(190, 3, 15)
            val ref = CampaignRef(heroA, ScenarioId("test"), "Player A", 155)

            // 1. Before any epoch exists, legacy sync and legacy batch work.
            val legacySync = h.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = ref,
                    currentDate = day15,
                    playerHero = HeroRef(heroA, "Player A"),
                    sessionEpoch = null,
                ),
            )
            assertNull(legacySync.sessionEpoch)
            val key = legacySync.campaignKey
            val legacyBatch = h.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = key,
                    sessionEpoch = null,
                    batchSequence = null,
                    events = listOf(swornDayTick(day15)),
                ),
            )
            assertEquals(1, (legacyBatch as EventIngestionResult.Accepted).processedEvents)

            // 2. Upgrade to epoch 1.
            val epoch1 = h.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = ref,
                    currentDate = day15,
                    playerHero = HeroRef(heroA, "Player A"),
                    sessionEpoch = 1L,
                ),
            )
            assertEquals(1L, epoch1.sessionEpoch)
            h.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = key,
                    sessionEpoch = 1L,
                    batchSequence = 1L,
                    events = listOf(swornDayTick(day15)),
                ),
            )
            assertNotNull(h.proofs.profileFor(key.value, 1L, day15.gameDay))

            // 3. Legacy sync and legacy batch are now rejected.
            val legacySyncConflict = assertFailsWith<BridgeSessionConflict> {
                h.session.syncSession(
                    BridgeSyncSessionRequest(
                        schemaVersion = ContractProtocol.VERSION,
                        campaign = ref,
                        currentDate = day15,
                        playerHero = HeroRef(heroA, "Player A"),
                        sessionEpoch = null,
                    ),
                )
            }
            assertEquals("session_required", legacySyncConflict.reason)
            assertEquals(1L, legacySyncConflict.currentEpoch)

            val legacyBatchConflict = assertFailsWith<BridgeSessionConflict> {
                h.processor.process(
                    BridgeSendEventsRequest(
                        campaignKey = key,
                        sessionEpoch = null,
                        batchSequence = null,
                        events = listOf(swornDayTick(day15)),
                    ),
                )
            }
            assertEquals("session_required", legacyBatchConflict.reason)
            assertEquals(1L, legacyBatchConflict.currentEpoch)

            // 4. Valid same-epoch replay preserves proof.
            val replaySync = h.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = ref,
                    currentDate = day15,
                    playerHero = HeroRef(heroA, "Player A"),
                    sessionEpoch = 1L,
                ),
            )
            assertEquals(1L, replaySync.sessionEpoch)
            assertNotNull(h.proofs.profileFor(key.value, 1L, day15.gameDay))

            // 5. Valid epoch 2 to day 14 truly rewinds, resets proof, and accepts new sequence 1.
            val epoch2 = h.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = ref,
                    currentDate = day14,
                    playerHero = HeroRef(heroA, "Player A"),
                    sessionEpoch = 2L,
                ),
            )
            assertEquals(2L, epoch2.sessionEpoch)
            assertEquals(day15.gameDay, epoch2.rewoundFromDay)
            assertNull(h.proofs.profileFor(key.value, 1L, day15.gameDay))

            // Stale epoch 1 is now rejected.
            val staleConflict = assertFailsWith<BridgeSessionConflict> {
                h.session.syncSession(
                    BridgeSyncSessionRequest(
                        schemaVersion = ContractProtocol.VERSION,
                        campaign = ref,
                        currentDate = day14,
                        playerHero = HeroRef(heroA, "Player A"),
                        sessionEpoch = 1L,
                    ),
                )
            }
            assertEquals("stale_session", staleConflict.reason)
            assertEquals(2L, staleConflict.currentEpoch)

            // Epoch 2 accepts fresh sequence 1.
            val seq1AfterRewind = h.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = key,
                    sessionEpoch = 2L,
                    batchSequence = 1L,
                    events = listOf(swornDayTick(day14)),
                ),
            )
            assertEquals(1, (seq1AfterRewind as EventIngestionResult.Accepted).processedEvents)
            assertEquals(1L, h.db.bridgeSessionDao().active()?.batchSequence)
            val journal = h.overview.journal(key.value, 2L, heroA)
            assertTrue(
                requireNotNull(journal.lookup).rows.any { row ->
                    row.partner.heroId == HeroId("b") &&
                        row.facts.any { it.code == LookupFactCode.SWORN_BOND }
                },
            )
        }
    }

    @Test
    fun r1_4_rewindRollbackPreservesOldSessionAndSecondWriterSeesCommittedEpoch() = runBlocking {
        // Part A: Inject failure after valid rewind writes before commit -> rollback keeps epoch 1 & receipt; retry succeeds once.
        var failNextTx = false
        openHarness("r1-4-rollback", txWrapper = { raw ->
            object : TransactionRunner {
                override suspend fun <T> inTransaction(
                    afterCommit: (T) -> Unit,
                    block: suspend () -> T,
                ): T = raw.inTransaction(afterCommit = afterCommit) {
                    val result = block()
                    if (failNextTx) {
                        failNextTx = false
                        throw IllegalStateException("injected failure before commit")
                    }
                    result
                }
            }
        }).use { h ->
            val heroA = HeroId("a")
            val day14 = GameDate(190, 3, 14)
            val day15 = GameDate(190, 3, 15)
            val ref = CampaignRef(heroA, ScenarioId("test"), "Player A", 155)

            val key = h.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = ref,
                    currentDate = day15,
                    playerHero = HeroRef(heroA, "Player A"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey
            h.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = key,
                    sessionEpoch = 1L,
                    batchSequence = 1L,
                    events = listOf(swornDayTick(day15)),
                ),
            )
            val sessionBefore = requireNotNull(h.db.bridgeSessionDao().active())
            val proofBefore = h.proofs.profileFor(key.value, 1L, day15.gameDay)

            failNextTx = true
            assertFailsWith<IllegalStateException> {
                h.session.syncSession(
                    BridgeSyncSessionRequest(
                        schemaVersion = ContractProtocol.VERSION,
                        campaign = ref,
                        currentDate = day14,
                        playerHero = HeroRef(heroA, "Player A"),
                        sessionEpoch = 2L,
                    ),
                )
            }
            // Rolled back: epoch 1, receipt, campaign day 15, and proof all remain intact.
            assertEquals(sessionBefore, h.db.bridgeSessionDao().active())
            assertEquals(day15.gameDay, h.db.campaignDao().findByKey(key.value)?.lastSeenGameDay)
            assertEquals(proofBefore, h.proofs.profileFor(key.value, 1L, day15.gameDay))

            // Retry succeeds once.
            val retry = h.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = ref,
                    currentDate = day14,
                    playerHero = HeroRef(heroA, "Player A"),
                    sessionEpoch = 2L,
                ),
            )
            assertEquals(2L, retry.sessionEpoch)
            assertEquals(day15.gameDay, retry.rewoundFromDay)
            assertEquals(2L, h.db.bridgeSessionDao().active()?.epoch)
            assertEquals(day14.gameDay, h.db.campaignDao().findByKey(key.value)?.lastSeenGameDay)
        }

        // Part B: Legacy sync waits behind writer creating epoch 1, reads committed session, and is rejected.
        val writer1Entered = CompletableDeferred<Unit>()
        val releaseWriter1 = CompletableDeferred<Unit>()
        var blockFirstTx = true
        openHarness("r1-4-two-writers", txWrapper = { raw ->
            object : TransactionRunner {
                override suspend fun <T> inTransaction(
                    afterCommit: (T) -> Unit,
                    block: suspend () -> T,
                ): T = raw.inTransaction(afterCommit = afterCommit) {
                    val result = block()
                    if (blockFirstTx) {
                        blockFirstTx = false
                        writer1Entered.complete(Unit)
                        releaseWriter1.await()
                    }
                    result
                }
            }
        }).use { h ->
            val heroA = HeroId("a")
            val day15 = GameDate(190, 3, 15)
            val ref = CampaignRef(heroA, ScenarioId("test"), "Player A", 155)

            val writer1 = async(Dispatchers.IO) {
                h.session.syncSession(
                    BridgeSyncSessionRequest(
                        schemaVersion = ContractProtocol.VERSION,
                        campaign = ref,
                        currentDate = day15,
                        playerHero = HeroRef(heroA, "Player A"),
                        sessionEpoch = 1L,
                    ),
                )
            }
            writer1Entered.await()

            val writer2 = async(Dispatchers.IO) {
                assertFailsWith<BridgeSessionConflict> {
                    h.session.syncSession(
                        BridgeSyncSessionRequest(
                            schemaVersion = ContractProtocol.VERSION,
                            campaign = ref,
                            currentDate = GameDate(190, 3, 14),
                            playerHero = HeroRef(heroA, "Player A"),
                            sessionEpoch = null,
                        ),
                    )
                }
            }
            releaseWriter1.complete(Unit)

            val created = writer1.await()
            val conflict = writer2.await()
            assertEquals(1L, created.sessionEpoch)
            assertEquals("session_required", conflict.reason)
            assertEquals(1L, conflict.currentEpoch)
            assertEquals(day15.gameDay, h.db.campaignDao().findByKey(created.campaignKey.value)?.lastSeenGameDay)
        }
    }
}
