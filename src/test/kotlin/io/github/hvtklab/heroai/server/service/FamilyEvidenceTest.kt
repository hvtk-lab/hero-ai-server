package io.github.hvtklab.heroai.server.service

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.social.model.SiblingRole
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.infra.database.HeroAiDatabase
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class FamilyEvidenceTest {
    private val child = HeroId("child-A")
    private val father = HeroId("parent-B")
    private val start = GameDate(0, 4, 7)

    private fun replay(): BridgeSendEventsRequest {
        val json = checkNotNull(javaClass.getResource("/family-replay.json")).readText()
        val sibling = File("../hero-ai-contract/fixtures/v1/family-replay.json")
        if (sibling.exists()) assertEquals(sibling.readLines(), json.lines().dropLastWhile { it.isEmpty() })
        return ContractJson.decodeFromString(json)
    }

    @Test
    fun partialReadRetryReloadAndRewind() = databaseTest { path ->
        val batch = replay()
        val key = withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, start)
            val request = batch.copy(campaignKey = key)
            val accepted = services.ingestion.ingest(request)
            assertEquals(accepted, services.ingestion.ingest(request))
            val rows = db.familyEvidenceDao().history(key.value, child.value)
            assertEquals(listOf(100, 101, 102), rows.map { it.observedDay })
            for (row in rows) {
                assertEquals(setOf(father), read(row.scenarioJson).fathers)
                assertEquals(emptySet(), read(row.liveJson).mothers)
                assertEquals(SiblingRole.SIBLING, read(row.liveJson).siblings?.get(HeroId("sibling-C")))
                assertEquals(0, read(row.liveJson).unknownRoleCodes?.get(HeroId("other-D")))
            }
            assertEquals(setOf(father), read(rows.first().liveJson).fathers)
            assertNull(read(rows[1].liveJson).fathers)
            assertEquals(emptySet(), read(rows.last().liveJson).fathers)
            val reverse = db.familyEvidenceDao().history(key.value, father.value).single()
            assertEquals(setOf(child), read(reverse.liveJson).children)
            assertNull(reverse.scenarioJson)
            assertEquals(SpecialRelationType.FATHER, db.specialRelationDao().findByOwner(key.value, child.value).single().role)
            assertTrue(db.specialRelationDao().findByOwner(key.value, father.value).isEmpty())
            key
        }
        withDatabase(path) { db ->
            val services = Services(db)
            val evidence = db.familyEvidenceDao()
            assertEquals(3, evidence.history(key.value, child.value).size)
            val other = services.sync(2, start, "other")
            val first = batch.events.first() as DayTickEvent
            val oneWay = first.copy(heroes = listOf(first.heroes.first()))
            services.ingestion.ingest(batch.copy(campaignKey = other, sessionEpoch = 2, events = listOf(oneWay)))
            assertTrue(evidence.history(other.value, father.value).isEmpty())
            assertEquals(key, services.sync(3, start))
            assertEquals(100, evidence.history(key.value, child.value).single().observedDay)
            assertEquals(1, evidence.history(other.value, child.value).size)
            services.ingestion.ingest(batch.copy(campaignKey = key, sessionEpoch = 3))
            assertEquals(listOf(100, 101, 102), evidence.history(key.value, child.value).map { it.observedDay })
        }
    }

    @Test
    fun legacyUpgradePreservesRolesAndOnlyNewEvidenceChangesHistory() = databaseTest { path ->
        val legacy = HeroSnapshot(child, "A", nativeSocial = NativeSocialSnapshot(
            specialRelations = mapOf(father to SpecialRelationType.FATHER),
        ))
        val key = withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, start)
            services.ingestion.ingest(replay().copy(
                campaignKey = key, events = listOf(DayTickEvent(start, listOf(legacy))),
            ))
            assertTrue(db.familyEvidenceDao().history(key.value, child.value).isEmpty())
            key
        }
        BundledSQLiteDriver().open(path).use {
            it.execSQL("DROP TABLE family_evidence")
            it.execSQL("PRAGMA user_version = 9")
        }
        withDatabase(path) { db ->
            val services = Services(db)
            assertEquals(key, services.sync(2, start))
            assertTrue(db.familyEvidenceDao().history(key.value, child.value).isEmpty())
            val ids = setOf(father, HeroId("another"))
            fun report(parents: Set<HeroId>) = legacy.copy(nativeSocial = NativeSocialSnapshot(
                liveFamily = NativeFamilySnapshot(fathers = parents, children = setOf(father)),
            ))
            val reports = listOf(report(ids), report(ids.reversed().toSet()), legacy.copy(nativeSocial = null))
            services.ingestion.ingest(replay().copy(
                campaignKey = key, sessionEpoch = 2,
                events = reports.map { DayTickEvent(start, listOf(it)) },
            ))
            val rows = db.familyEvidenceDao().history(key.value, child.value)
            assertEquals(2, rows.size)
            assertEquals(ids, read(rows.first().liveJson).fathers)
            assertEquals(setOf(father), read(rows.first().liveJson).children)
            assertNull(rows.last().liveJson)
            assertEquals(SpecialRelationType.FATHER, db.specialRelationDao().findByOwner(key.value, child.value).single().role)
        }
    }

    private fun read(json: String?) = ContractJson.decodeFromString<NativeFamilySnapshot>(checkNotNull(json))

    private suspend fun <T> withDatabase(path: String, block: suspend (HeroAiDatabase) -> T): T {
        val db = openHeroAiDatabase(path)
        try {
            return block(db)
        } finally {
            db.close()
        }
    }

    private fun databaseTest(block: suspend (String) -> Unit) = runTest {
        val dir = Files.createTempDirectory("family-evidence").toFile()
        try {
            block(dir.resolve("memory.db").absolutePath)
        } finally {
            dir.deleteRecursively()
        }
    }

    private class Services(db: HeroAiDatabase) {
        private val tx = RoomTransactionRunner(db)
        private val session = SessionService(
            db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
            pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
            specialRelationDao = db.specialRelationDao(), nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
        )
        val ingestion = EventIngestionService(
            db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
            BattleBondProcessor(), DailySocialProcessor(), MonthlyDecayProcessor(), tx,
            pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
            specialRelationDao = db.specialRelationDao(), nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
        )

        suspend fun sync(epoch: Long, day: GameDate, scenario: String = "main") = session.syncSession(
            BridgeSyncSessionRequest(
                campaign = CampaignRef(HeroId("player"), ScenarioId(scenario), "P", 170),
                currentDate = day, playerHero = HeroRef(HeroId("player"), "P"), sessionEpoch = epoch,
            ),
        ).campaignKey
    }
}
