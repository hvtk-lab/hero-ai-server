package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.event.BattleEndedEvent
import io.github.hvtklab.heroai.contract.event.BattleSide
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class IngestionTelemetryTest {
    private val campaign = CampaignRef(
        playerId = HeroId("hero_caocao"),
        scenarioId = ScenarioId("scenario_190"),
        playerName = "Cao Cao",
        birthYear = 155,
    )
    private val player = HeroRef(HeroId("hero_caocao"), "Cao Cao")

    @Test
    fun formattersIncludeStageBreakdownsAndThresholdsDefaultTo500Ms() {
        assertEquals(500L, EventIngestionService.SLOW_THRESHOLD_MS)
        assertEquals(500L, SessionService.SLOW_SYNC_THRESHOLD_MS)

        val dayTickLine = DayTickLatency(
            campaignKey = "cmp-1",
            gameDay = 57075,
            heroCount = 42,
            bondCount = 120,
            changeCount = 5,
            queuedCommands = 8,
            loadMs = 110,
            evalMs = 240,
            persistMs = 180,
            totalMs = 530,
        ).formatSlowLog()
        assertTrue(dayTickLine.contains("campaign=cmp-1"))
        assertTrue(dayTickLine.contains("day=57075"))
        assertTrue(dayTickLine.contains("heroes=42"))
        assertTrue(dayTickLine.contains("bonds=120"))
        assertTrue(dayTickLine.contains("changes=5"))
        assertTrue(dayTickLine.contains("queued=8"))
        assertTrue(dayTickLine.contains("totalMs=530"))
        assertTrue(dayTickLine.contains("loadMs=110, evalMs=240, persistMs=180"))

        val syncLine = SessionSyncLatency(
            campaignKey = "cmp-1",
            gameDay = 57000,
            isRewind = true,
            rewindMs = 420,
            upsertMs = 95,
            totalMs = 520,
        ).formatSlowLog()
        assertTrue(syncLine.contains("campaign=cmp-1"))
        assertTrue(syncLine.contains("day=57000"))
        assertTrue(syncLine.contains("rewind=true"))
        assertTrue(syncLine.contains("totalMs=520"))
        assertTrue(syncLine.contains("rewindMs=420, upsertMs=95"))
    }

    @Test
    fun fastTicksAndSyncsProduceZeroTelemetryLogsWhileSlowOnesEmitStageBreakdown() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-telemetry-test").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)

        try {
            val tx = RoomTransactionRunner(db)
            val syncTimestampsNs = ArrayDeque<Long>()
            val syncLogs = mutableListOf<String>()
            val sessionService = SessionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
                nanoTime = { syncTimestampsNs.removeFirst() },
                slowLog = syncLogs::add,
            )

            // Fast sync (total 499ms < 500ms) -> 0 logs
            syncTimestampsNs.addAll(listOf(0L, 100_000_000L, 499_000_000L, 499_000_000L))
            val sync1 = sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = campaign, currentDate = GameDate(190, 3, 20), playerHero = player),
            )
            assertTrue(syncLogs.isEmpty())

            // Slow rewind sync (rewind=350ms, upsert=160ms, total=530ms >= 500ms) -> 1 log
            syncTimestampsNs.addAll(listOf(0L, 10_000_000L, 360_000_000L, 365_000_000L, 525_000_000L, 530_000_000L))
            sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = campaign, currentDate = GameDate(190, 3, 15), playerHero = player),
            )
            assertEquals(1, syncLogs.size)
            assertTrue(syncLogs.single().contains("rewind=true"))
            assertTrue(syncLogs.single().contains("totalMs=530"))
            assertTrue(syncLogs.single().contains("rewindMs=350, upsertMs=160"))

            val ingestTimestampsNs = ArrayDeque<Long>()
            val ingestLogs = mutableListOf<String>()
            val ingestionService = EventIngestionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                battleBondProcessor = BattleBondProcessor(random = Random(7)),
                dailySocialProcessor = DailySocialProcessor(random = Random(7)),
                monthlyDecayProcessor = MonthlyDecayProcessor(),
                transactionRunner = tx,
                nanoTime = { ingestTimestampsNs.removeFirst() },
                slowLog = ingestLogs::add,
            )

            val roster = listOf(
                HeroSnapshot(HeroId("hero_caocao"), "Cao Cao"),
                HeroSnapshot(HeroId("hero_xiahou"), "Xiahou Dun"),
            )

            // Fast DayTick (498ms tick, 499ms batch < 500ms) -> 0 logs, ingestion still accepted
            ingestTimestampsNs.addAll(listOf(
                0L,           // batchStart
                1_000_000L,   // tickStart
                100_000_000L, // afterLoad (99ms)
                250_000_000L, // afterEval (150ms)
                499_000_000L, // tickEnd (persist=249ms, total=498ms)
                499_000_000L, // batchEnd (499ms)
            ))
            val fastResult = ingestionService.ingest(
                BridgeSendEventsRequest(
                    campaignKey = sync1.campaignKey,
                    events = listOf(DayTickEvent(GameDate(190, 3, 15), roster)),
                ),
            )
            assertEquals(EventIngestionResult.Accepted(processedEvents = 1, queuedCommands = 0), fastResult)
            assertTrue(ingestLogs.isEmpty())

            // Slow DayTick (load=120ms, eval=250ms, persist=180ms, total=550ms) -> single detailed log
            ingestTimestampsNs.addAll(listOf(
                0L,           // batchStart
                0L,           // tickStart
                120_000_000L, // afterLoad (120ms)
                370_000_000L, // afterEval (250ms)
                550_000_000L, // tickEnd (180ms, total=550ms)
                560_000_000L, // batchEnd (slow tick already logged)
            ))
            val slowResult = ingestionService.ingest(
                BridgeSendEventsRequest(
                    campaignKey = sync1.campaignKey,
                    events = listOf(DayTickEvent(GameDate(190, 3, 16), roster)),
                ),
            )
            assertEquals(EventIngestionResult.Accepted(processedEvents = 1, queuedCommands = 0), slowResult)
            assertEquals(1, ingestLogs.size)
            val logLine = ingestLogs.single()
            assertTrue(logLine.contains("Slow DayTick ingestion"))
            assertTrue(logLine.contains("heroes=2"))
            assertTrue(logLine.contains("totalMs=550"))
            assertTrue(logLine.contains("loadMs=120, evalMs=250, persistMs=180"))

            // Slow non-DayTick batch (600ms >= 500ms) -> logs batch summary
            ingestLogs.clear()
            ingestTimestampsNs.addAll(listOf(0L, 600_000_000L))
            val battleResult = ingestionService.ingest(
                BridgeSendEventsRequest(
                    campaignKey = sync1.campaignKey,
                    events = listOf(
                        BattleEndedEvent(
                            date = GameDate(190, 3, 17),
                            cityId = CityId("city_guandu"),
                            cityName = "Guandu",
                            sides = listOf(BattleSide(won = true, participantIds = listOf(HeroId("hero_caocao"), HeroId("hero_xiahou")))),
                        ),
                    ),
                ),
            )
            assertTrue(battleResult is EventIngestionResult.Accepted)
            assertEquals(1, ingestLogs.size)
            assertTrue(ingestLogs.single().contains("Slow event batch ingestion"))
            assertTrue(ingestLogs.single().contains("totalMs=600"))
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
