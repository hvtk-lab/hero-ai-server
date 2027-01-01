package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.ClanId
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.session.ContractProtocol
import io.github.hvtklab.heroai.contract.social.observation.NativeClanSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MonthlyMajorEventsProcessor
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.Locale
import kotlin.random.Random
import kotlin.system.measureNanoTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

@EnabledIfEnvironmentVariable(named = "HVTK_WORLD_BENCHMARK", matches = "1")
class WorldContextBenchmarkTest {
    @Test fun roster600() = runBlocking { benchmark(600) }
    @Test fun roster1200() = runBlocking { benchmark(1200) }

    private suspend fun benchmark(size: Int) {
        val runtime = Runtime.getRuntime()
        assertEquals(128L * 1024 * 1024, runtime.maxMemory())
        val directory = Files.createTempDirectory("world-context-benchmark").toFile()
        val db = openHeroAiDatabase(directory.resolve("memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
            )
            var commandNumber = 0
            val nextId = { CommandId("benchmark-${++commandNumber}") }
            val processor = EventIngestionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(Random(1), nextId), DailySocialProcessor(random = Random(1), nextCommandId = nextId),
                MonthlyDecayProcessor(nextId), tx,
                monthlyMajorEventsProcessor = MonthlyMajorEventsProcessor(random = Random(1), nextCommandId = nextId),
                pendingChoiceDao = db.pendingChoiceDao(), nextCommandId = nextId, bridgeSessionDao = db.bridgeSessionDao(),
                playerCrushDao = db.playerCrushDao(), socialBondDao = db.socialBondDao(),
                bondEvidenceDao = db.bondEvidenceDao(), nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
                familyEvidenceDao = db.familyEvidenceDao(), organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(), organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(), socialBondDao = db.socialBondDao(),
            )
            val ids = List(size) { HeroId("hero-$it") }
            val player = ids.first()
            val roster = ids.mapIndexed { index, id ->
                val family = if (index >= 20 && index % 3 == 0) {
                    NativeFamilySnapshot(fathers = setOf(ids[index - 20]))
                } else null
                HeroSnapshot(id, "Officer $index", nativeSocial = family?.let { NativeSocialSnapshot(liveFamily = it) })
            }
            val clans = ids.chunked(10).mapIndexed { index, members ->
                ClanId("clan-$index") to NativeClanSnapshot(members.first(), members.toSet())
            }.toMap()
            val start = GameDate(190, 1, 1)
            val key = session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("benchmark"), "Player", 155),
                    currentDate = start, playerHero = HeroRef(player, "Player"), sessionEpoch = 1L,
                ),
            ).campaignKey
            var sequence = 0L
            suspend fun tick(date: GameDate) {
                val receipt = processor.ingest(
                    BridgeSendEventsRequest(
                        campaignKey = key, events = listOf(DayTickEvent(date, roster, liveClans = clans)),
                        sessionEpoch = 1L, batchSequence = ++sequence,
                    ),
                )
                assertEquals(1, (receipt as EventIngestionResult.Accepted).processedEvents)
            }
            tick(start)
            val monthly = mutableListOf<Long>()
            val regular = mutableListOf<Long>()
            val lookup = mutableListOf<Long>()
            val heapPools = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == java.lang.management.MemoryType.HEAP }
            repeat(120) { index ->
                val month = index + 1
                val date = GameDate(start.year + month / 12, month % 12 + 1, 1)
                // Advance the clock to the previous month's last day outside the measurement.
                val previous = GameDate(start.year + index / 12, index % 12 + 1, 31)
                tick(previous)
                if (index == 20) heapPools.forEach { it.resetPeakUsage() }
                val monthlyNs = measureNanoTime { tick(date) }
                val regularNs = measureNanoTime { tick(date.copy(day = 2)) }
                val lookupNs = measureNanoTime { assertNotNull(overview.journal(key.value, 1L, player).lookup) }
                if (index >= 20) {
                    monthly += monthlyNs
                    regular += regularNs
                    lookup += lookupNs
                }
            }
            for ((name, times) in listOf("lookup" to lookup, "regular" to regular, "monthly" to monthly)) {
                val sorted = times.sorted()
                println(String.format(Locale.ROOT, "WORLD_BENCHMARK size=%d %s p50=%.3f p95=%.3f", size, name,
                    (sorted[49] + sorted[50]) / 2e6, sorted[94] / 1e6))
            }
            println("WORLD_BENCHMARK size=$size heapPoolPeaksBytes=${heapPools.associate { it.name to it.peakUsage.used }}")
        } finally {
            db.close()
            directory.deleteRecursively()
        }
    }
}
