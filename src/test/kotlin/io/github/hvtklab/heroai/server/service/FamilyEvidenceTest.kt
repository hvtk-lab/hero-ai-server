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
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.model.FamilyCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSource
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
    private val sibling = HeroId("sibling-C")
    private val other = HeroId("other-D")
    private val start = GameDate(0, 4, 7)

    private fun replay(): BridgeSendEventsRequest {
        val json = checkNotNull(javaClass.getResource("/family-replay.json")).readText()
        val siblingFixture = File("../hero-ai-contract/fixtures/v1/family-replay.json")
        if (siblingFixture.exists()) assertEquals(siblingFixture.readLines(), json.lines().dropLastWhile { it.isEmpty() })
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
            // Repeat delivery is idempotent across both edges and coverage.
            assertEquals(accepted, services.ingestion.ingest(request))

            val dao = db.familyEvidenceDao()

            // Live father coverage transitioned: Day 100 PRESENT -> Day 101 UNAVAILABLE -> Day 102 EMPTY.
            val liveFatherCoverage = dao.findCoverageHistoryByOwner(key.value, child.value)
                .filter { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS }
            assertEquals(
                listOf(
                    100 to FamilyCoverageStatus.PRESENT,
                    101 to FamilyCoverageStatus.UNAVAILABLE,
                    102 to FamilyCoverageStatus.EMPTY,
                ),
                liveFatherCoverage.map { it.observedDay to it.status },
            )

            // Scenario father stays active and distinct from the ended live father observation.
            val childHistory = dao.findEdgeHistoryByOwner(key.value, child.value)
            val scenarioFather = childHistory.single {
                it.source == FamilyEvidenceSource.SCENARIO && it.slot == FamilyEvidenceSlot.FATHERS
            }
            assertEquals(father.value, scenarioFather.targetId)
            assertEquals(FamilyEdgeRole.FATHER, scenarioFather.role)
            assertEquals(100, scenarioFather.observedDay)
            assertNull(scenarioFather.endedDay)

            val liveFather = childHistory.single {
                it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS
            }
            assertEquals(father.value, liveFather.targetId)
            assertEquals(100, liveFather.observedDay)
            assertEquals(102, liveFather.endedDay)

            // Mothers slot was confirmed EMPTY on Day 100 and stayed unchanged.
            val liveMothersCoverage = dao.findCoverageHistoryByOwner(key.value, child.value)
                .filter { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.MOTHERS }
            assertEquals(listOf(100 to FamilyCoverageStatus.EMPTY), liveMothersCoverage.map { it.observedDay to it.status })

            // Sibling and unknown role code preserved distinctly on active edges.
            val activeChildEdges = dao.findActiveEdgesByOwner(key.value, child.value)
            val siblingEdge = activeChildEdges.single { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.SIBLINGS }
            assertEquals(sibling.value, siblingEdge.targetId)
            assertEquals(FamilyEdgeRole.SIBLING, siblingEdge.role)
            assertNull(siblingEdge.unknownCode)

            val unknownEdge = activeChildEdges.single {
                it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.UNKNOWN_ROLE_CODES
            }
            assertEquals(other.value, unknownEdge.targetId)
            assertEquals(FamilyEdgeRole.UNKNOWN, unknownEdge.role)
            assertEquals(0, unknownEdge.unknownCode)

            // Reverse query by targetId enables multi-generation traversal without mirroring on write.
            val incomingToFather = dao.findActiveEdgesByTarget(key.value, father.value)
            assertEquals(listOf(child.value), incomingToFather.map { it.ownerId })
            assertEquals(FamilyEvidenceSource.SCENARIO, incomingToFather.single().source)

            // Father's own live children observation is directional (owner=parent-B -> target=child-A) with no scenario row.
            val fatherEdges = dao.findActiveEdgesByOwner(key.value, father.value)
            assertEquals(1, fatherEdges.size)
            assertEquals(child.value, fatherEdges.single().targetId)
            assertEquals(FamilyEdgeRole.CHILD, fatherEdges.single().role)
            assertEquals(FamilyEvidenceSource.LIVE, fatherEdges.single().source)
            assertTrue(
                dao.findCoverageHistoryByOwner(key.value, father.value)
                    .none { it.source == FamilyEvidenceSource.SCENARIO },
            )

            // Compatibility special_relations untouched and one-sided.
            assertEquals(SpecialRelationType.FATHER, db.specialRelationDao().findByOwner(key.value, child.value).single().role)
            assertTrue(db.specialRelationDao().findByOwner(key.value, father.value).isEmpty())
            key
        }

        // Reload, verify campaign isolation, one-sided capture, and rewind reopening ended live father edge.
        withDatabase(path) { db ->
            val services = Services(db)
            val dao = db.familyEvidenceDao()

            // Reload preserves Day 100-102 history intact.
            assertEquals(
                3,
                dao.findCoverageHistoryByOwner(key.value, child.value)
                    .count { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS },
            )

            // Campaign isolation + one-sided observation supplies no reverse observation.
            val otherCampaign = services.sync(2, start, "other")
            val firstTick = batch.events.first() as DayTickEvent
            val oneWay = firstTick.copy(heroes = listOf(firstTick.heroes.first()))
            services.ingestion.ingest(batch.copy(campaignKey = otherCampaign, sessionEpoch = 2, events = listOf(oneWay)))
            assertTrue(dao.findEdgeHistoryByOwner(otherCampaign.value, father.value).isEmpty())
            assertTrue(dao.findCoverageHistoryByOwner(otherCampaign.value, father.value).isEmpty())

            // Rewind primary campaign to Day 100: reverts Day 101/102 coverage AND reopens the Day 100 live father edge!
            assertEquals(key, services.sync(3, start))
            val rewoundCoverage = dao.findCoverageHistoryByOwner(key.value, child.value)
                .filter { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS }
            assertEquals(listOf(100 to FamilyCoverageStatus.PRESENT), rewoundCoverage.map { it.observedDay to it.status })
            val reopenedLiveFather = dao.findActiveEdgesByOwner(key.value, child.value)
                .single { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS }
            assertEquals(father.value, reopenedLiveFather.targetId)
            assertNull(reopenedLiveFather.endedDay)
            // Other campaign unaffected by primary rewind.
            assertEquals(1, dao.findActiveEdgesByOwner(otherCampaign.value, child.value).count {
                it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS
            })

            // Re-ingesting full replay restores Day 100-102 cleanly.
            services.ingestion.ingest(batch.copy(campaignKey = key, sessionEpoch = 3))
            assertEquals(
                listOf(100, 101, 102),
                dao.findCoverageHistoryByOwner(key.value, child.value)
                    .filter { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS }
                    .map { it.observedDay },
            )
        }
    }

    @Test
    fun failedReadCannotRemoveKnownParent() = databaseTest { path ->
        val day1 = GameDate(0, 4, 7)
        val day2 = GameDate(0, 4, 8)
        withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, day1)
            val tick1 = DayTickEvent(
                day1,
                listOf(
                    HeroSnapshot(
                        child, "A",
                        nativeSocial = NativeSocialSnapshot(
                            liveFamily = NativeFamilySnapshot(fathers = setOf(father)),
                        ),
                    ),
                ),
            )
            val tick2Partial = DayTickEvent(
                day2,
                listOf(
                    HeroSnapshot(
                        child, "A",
                        nativeSocial = NativeSocialSnapshot(
                            liveFamily = NativeFamilySnapshot(fathers = null),
                        ),
                    ),
                ),
            )
            services.ingestion.ingest(replay().copy(campaignKey = key, events = listOf(tick1, tick2Partial)))
            val dao = db.familyEvidenceDao()
            val active = dao.findActiveEdgesByOwner(key.value, child.value)
            assertEquals(1, active.size)
            assertEquals(father.value, active.single().targetId)
            assertNull(active.single().endedDay)
            val coverage = dao.findCoverageHistoryByOwner(key.value, child.value)
                .filter { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS }
            assertEquals(
                listOf(100 to FamilyCoverageStatus.PRESENT, 101 to FamilyCoverageStatus.UNAVAILABLE),
                coverage.map { it.observedDay to it.status },
            )
        }
    }

    @Test
    fun legacyUpgradePreservesRolesAndOnlyNewEvidenceChangesHistory() = databaseTest { path ->
        val legacy = HeroSnapshot(
            child, "A",
            nativeSocial = NativeSocialSnapshot(
                specialRelations = mapOf(father to SpecialRelationType.FATHER),
            ),
        )
        val key = withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, start)
            services.ingestion.ingest(
                replay().copy(campaignKey = key, events = listOf(DayTickEvent(start, listOf(legacy)))),
            )
            assertTrue(db.familyEvidenceDao().findEdgeHistoryByOwner(key.value, child.value).isEmpty())
            assertTrue(db.familyEvidenceDao().findCoverageHistoryByOwner(key.value, child.value).isEmpty())
            key
        }
        BundledSQLiteDriver().open(path).use {
            it.execSQL("DROP TABLE family_evidence_edges")
            it.execSQL("DROP TABLE family_evidence_coverage")
            it.execSQL("PRAGMA user_version = 9")
        }
        withDatabase(path) { db ->
            val services = Services(db)
            assertEquals(key, services.sync(2, start))
            assertTrue(db.familyEvidenceDao().findEdgeHistoryByOwner(key.value, child.value).isEmpty())

            val ids = setOf(father, HeroId("another"))
            fun report(parents: Set<HeroId>) = legacy.copy(
                nativeSocial = NativeSocialSnapshot(
                    liveFamily = NativeFamilySnapshot(fathers = parents, children = setOf(father)),
                ),
            )
            val reports = listOf(report(ids), report(ids.reversed().toSet()), legacy.copy(nativeSocial = null))
            services.ingestion.ingest(
                replay().copy(
                    campaignKey = key, sessionEpoch = 2,
                    events = reports.map { DayTickEvent(start, listOf(it)) },
                ),
            )
            val dao = db.familyEvidenceDao()
            // Different set orders did not duplicate edges; trailing null recorded UNAVAILABLE without ending edges.
            val activeFathers = dao.findActiveEdgesByOwner(key.value, child.value)
                .filter { it.slot == FamilyEvidenceSlot.FATHERS }
            assertEquals(ids.map { it.value }.toSet(), activeFathers.map { it.targetId }.toSet())
            val activeChildren = dao.findActiveEdgesByOwner(key.value, child.value)
                .filter { it.slot == FamilyEvidenceSlot.CHILDREN }
            assertEquals(listOf(father.value), activeChildren.map { it.targetId })

            val fatherCoverage = dao.findCoverageHistoryByOwner(key.value, child.value)
                .filter { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS }
            assertEquals(
                listOf(FamilyCoverageStatus.PRESENT, FamilyCoverageStatus.UNAVAILABLE),
                fatherCoverage.map { it.status },
            )
            assertEquals(SpecialRelationType.FATHER, db.specialRelationDao().findByOwner(key.value, child.value).single().role)
        }
    }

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
