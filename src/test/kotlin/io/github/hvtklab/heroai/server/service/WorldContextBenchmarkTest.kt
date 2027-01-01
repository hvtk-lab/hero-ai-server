package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationLevel
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.entity.PendingCommandEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PlayerCrushEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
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
import io.github.hvtklab.heroai.server.infra.database.SqlDiagnostics
import io.github.hvtklab.heroai.server.infra.database.SqlStatementCounts
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.Locale
import kotlin.random.Random
import kotlin.system.measureNanoTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

@EnabledIfEnvironmentVariable(named = "HVTK_WORLD_BENCHMARK", matches = "1")
class WorldContextBenchmarkTest {
    @Test fun roster600() = runBlocking { benchmark(600) }
    @Test fun roster1200() = runBlocking { benchmark(1200) }

    @Test fun richRoster600() = runBlocking { benchmark(600, rich = true) }
    @Test fun richRoster1200() = runBlocking { benchmark(1200, rich = true) }

    private suspend fun benchmark(size: Int, rich: Boolean = false) {
        val fixture = if (rich) "social" else "family-clan"
        val runtime = Runtime.getRuntime()
        assertEquals(128L * 1024 * 1024, runtime.maxMemory())
        val directory = Files.createTempDirectory("world-context-benchmark").toFile()
        val driver = BundledSQLiteDriver()
        val diagnostics = if (System.getenv("HVTK_WORLD_BENCHMARK_SQL") == "1") SqlDiagnostics(driver) else null
        val db = openHeroAiDatabase(directory.resolve("memory.db").absolutePath, diagnostics ?: driver)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
            )
            val proofs = ScenarioProofStore()
            var commandNumber = 0
            val nextId = { CommandId("benchmark-${++commandNumber}") }
            val processor = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(Random(1), nextId), DailySocialProcessor(random = Random(1), nextCommandId = nextId),
                MonthlyDecayProcessor(nextId), tx,
                monthlyMajorEventsProcessor = MonthlyMajorEventsProcessor(random = Random(1), nextCommandId = nextId),
                pendingChoiceDao = db.pendingChoiceDao(), nextCommandId = nextId, bridgeSessionDao = db.bridgeSessionDao(),
                playerCrushDao = db.playerCrushDao(), socialBondDao = db.socialBondDao(),
                bondEvidenceDao = db.bondEvidenceDao(), nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
                familyEvidenceDao = db.familyEvidenceDao(), organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(), scenarioProofs = proofs,
            )
            val overview = SocialOverviewService.fromDatabase(db, session, tx, proofs)
            val ids = List(size) { HeroId("hero-$it") }
            val player = ids.first()
            val roster = ids.mapIndexed { index, id ->
                val family = if (rich && index == 3) {
                    NativeFamilySnapshot(fathers = setOf(ids[2]))
                } else if (index >= 20 && index % 3 == 0) {
                    NativeFamilySnapshot(fathers = setOf(ids[index - 20]))
                } else null
                if (!rich) {
                    HeroSnapshot(id, "Officer $index", nativeSocial = family?.let { NativeSocialSnapshot(liveFamily = it) })
                } else {
                    val sworn = when (index) {
                        2 -> setOf(ids[3])
                        3 -> setOf(ids[2])
                        else -> emptySet()
                    }
                    HeroSnapshot(
                        id, "Officer $index", age = 30, gender = HeroGender.MALE, traits = listOf("LikeWine"),
                        nativePlayerMetrics = if (index == 1) RelationMetrics(favor = 1800) else RelationMetrics(),
                        nativeSocial = NativeSocialSnapshot(
                            liveFamily = family,
                            bonds = if (index in 4..5) null else NativeBondSnapshot(sworn, emptyMap(), emptySet()),
                            outgoingLevels = if (index == 8) mapOf(ids[9] to NativeRelationLevel(RelationLevel.AT_ODDS)) else null,
                        ),
                    )
                }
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
            suspend fun tick(date: GameDate, repair: Boolean = false) {
                val receipt = processor.process(
                    BridgeSendEventsRequest(
                        campaignKey = key, events = listOf(DayTickEvent(
                            date, roster, liveClans = clans,
                            repairSnapshotId = if (repair) "capture-${date.gameDay}" else null,
                        )),
                        sessionEpoch = 1L, batchSequence = ++sequence,
                    ),
                )
                assertEquals(1, (receipt as EventIngestionResult.Accepted).processedEvents)
            }
            val candidates = listOf(HeroPair.of(player, ids[1])) +
                (20 until size - 1 step 30).map { HeroPair.of(ids[it], ids[it + 1]) }
            if (rich) {
                val legacy = HeroPair.of(ids[4], ids[5])
                db.socialBondDao().insert(SocialBondEntity(
                    campaignKey = key.value, heroAId = legacy.heroA.value, heroBId = legacy.heroB.value,
                    bondType = BondType.BELOVED, status = SocialBondStatus.UNVERIFIED,
                    source = SocialBondSource.LEGACY, startedDay = start.gameDay,
                ))
                db.playerCrushDao().upsert(PlayerCrushEntity(key.value, ids[6].value))
                val pending = AdjustRelationMetricsCommand(nextId(), HeroPair.of(player, ids[7]), RelationMetrics(favor = 1))
                db.pendingCommandDao().insertAll(listOf(PendingCommandEntity(
                    campaignKey = key.value, commandId = pending.commandId.value, gameDay = start.gameDay,
                    payloadJson = ContractJson.encodeToString<ServerCommand>(pending),
                )))
            }
            tick(start)
            val monthly = mutableListOf<Long>()
            val regular = mutableListOf<Long>()
            val lookup = mutableListOf<Long>()
            val sqlByWorkload = linkedMapOf<String, MutableList<SqlStatementCounts>>()
            suspend fun sample(name: String, measured: Boolean, block: suspend () -> Unit): Long {
                if (diagnostics == null || !measured) return measureNanoTime { block() }
                val counts = SqlStatementCounts()
                val elapsed = measureNanoTime { diagnostics.measure(counts, block) }
                sqlByWorkload.getOrPut(name) { mutableListOf() } += counts
                return elapsed
            }
            val heapPools = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == java.lang.management.MemoryType.HEAP }
            repeat(120) { index ->
                val month = index + 1
                val date = GameDate(start.year + month / 12, month % 12 + 1, 1)
                // Advance the clock to the previous month's last day outside the measurement.
                val previous = GameDate(start.year + index / 12, index % 12 + 1, 31)
                tick(previous)
                if (rich) {
                    val repairs = db.pendingCommandDao().findUnacked(key.value).filter {
                        decodeStoredCommand(it.payloadJson) is RevokeRelationCommand
                    }
                    if (repairs.isNotEmpty()) db.pendingCommandDao().markAcked(key.value, repairs.map { it.commandId })
                    db.relationshipDao().upsertAll(candidates.map { pair ->
                        RelationshipEntity(key.value, pair.heroA.value, pair.heroB.value, previous.gameDay,
                            favor = 1700, favorBToA = 1600, battleCompat = 25, socialCompat = 20)
                    })
                }
                if (index == 20) heapPools.forEach { it.resetPeakUsage() }
                val measured = index >= 20
                val monthlyNs = sample("monthly", measured) { tick(date, repair = rich) }
                if (rich && index == 20) {
                    val queued = db.pendingCommandDao().findUnacked(key.value)
                    assertTrue(queued.any { decodeStoredCommand(it.payloadJson) is RevokeRelationCommand })
                    assertTrue(db.pendingChoiceDao().findActiveUnresolved(key.value).isNotEmpty())
                }
                val regularNs = sample("regular", measured) { tick(date.copy(day = 2)) }
                val lookupNs = sample("lookup", measured) { assertNotNull(overview.journal(key.value, 1L, player).lookup) }
                if (measured) {
                    monthly += monthlyNs
                    regular += regularNs
                    lookup += lookupNs
                }
            }
            for ((name, counts) in sqlByWorkload) {
                fun range(values: List<Int>) = "${values.min()}..${values.max()}"
                val total = range(counts.map { it.statements })
                val reads = range(counts.map { it.reads })
                val repeats = range(counts.map { it.repeatedReads })
                println("WORLD_BENCHMARK_SQL fixture=$fixture size=$size $name statements=$total reads=$reads repeatedReads=$repeats")
                assertEquals(true, counts.all { it.reads > 0 }, "SQL instrumentation lost the transaction context")
            }
            for ((name, times) in listOf("lookup" to lookup, "regular" to regular, "monthly" to monthly)) {
                val sorted = times.sorted()
                println(String.format(Locale.ROOT, "WORLD_BENCHMARK fixture=%s size=%d %s p50=%.3f p95=%.3f mean=%.3f", fixture, size, name,
                    (sorted[49] + sorted[50]) / 2e6, sorted[94] / 1e6, times.average() / 1e6))
            }
            println("WORLD_BENCHMARK fixture=$fixture size=$size heapPoolPeaksBytes=${heapPools.associate { it.name to it.peakUsage.used }}")
        } finally {
            db.close()
            directory.deleteRecursively()
        }
    }
}
