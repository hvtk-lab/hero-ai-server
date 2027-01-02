package io.github.hvtklab.heroai.server.service

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.ClanId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.social.journal.SocialJournalDto
import io.github.hvtklab.heroai.contract.social.lookup.LookupCoverageNotice
import io.github.hvtklab.heroai.contract.social.lookup.LookupFactCategory
import io.github.hvtklab.heroai.contract.social.lookup.LookupFactCode
import io.github.hvtklab.heroai.contract.social.lookup.LookupFactStatus
import io.github.hvtklab.heroai.contract.social.lookup.LookupFilter
import io.github.hvtklab.heroai.contract.social.lookup.LookupLineage
import io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus
import io.github.hvtklab.heroai.contract.social.lookup.LookupSiblingCertainty
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.SiblingRole
import io.github.hvtklab.heroai.contract.social.observation.NativeClanSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeHouseholdSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CuratedGenealogyCatalogue
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.SqlDiagnostics
import io.github.hvtklab.heroai.server.infra.database.SqlStatementCounts
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest

class SocialLookupProjectionTest {
    private val playerId = HeroId("hero_caocao")

    private fun fixtureHarness(
        dbPath: String,
        profileProvider: (String) -> io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot? = { null },
    ): Triple<SessionService, GameEventProcessor, SocialOverviewService> {
        val db = openHeroAiDatabase(dbPath)
        val tx = RoomTransactionRunner(db)
        val session = SessionService(
            campaignDao = db.campaignDao(),
            memoryDao = db.memoryDao(),
            relationshipDao = db.relationshipDao(),
            pendingCommandDao = db.pendingCommandDao(),
            transactionRunner = tx,
            bridgeSessionDao = db.bridgeSessionDao(),
            bondEvidenceDao = db.bondEvidenceDao(),
            socialBondDao = db.socialBondDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
            organizationEvidenceDao = db.organizationEvidenceDao(),
            heroDirectoryDao = db.heroDirectoryDao(),
            nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
        )
        val ingestion = GameEventProcessor(
            campaignDao = db.campaignDao(),
            memoryDao = db.memoryDao(),
            relationshipDao = db.relationshipDao(),
            pendingCommandDao = db.pendingCommandDao(),
            battleBondProcessor = BattleBondProcessor(random = Random(1)),
            dailySocialProcessor = DailySocialProcessor(random = Random(1)),
            monthlyDecayProcessor = MonthlyDecayProcessor(),
            transactionRunner = tx,
            bridgeSessionDao = db.bridgeSessionDao(),
            playerCrushDao = db.playerCrushDao(),
            bondEvidenceDao = db.bondEvidenceDao(),
            socialBondDao = db.socialBondDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
            organizationEvidenceDao = db.organizationEvidenceDao(),
            heroDirectoryDao = db.heroDirectoryDao(),
            nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
        )
        val overview = SocialOverviewService(
            sessionService = session,
            bridgeSessionDao = db.bridgeSessionDao(),
            relationshipDao = db.relationshipDao(),
            memoryDao = db.memoryDao(),
            transactionRunner = tx,
            playerCrushDao = db.playerCrushDao(),
            socialBondDao = db.socialBondDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
            scenarioProfileProvider = { key, _, _ -> profileProvider(key) },
            organizationEvidenceDao = db.organizationEvidenceDao(),
            heroDirectoryDao = db.heroDirectoryDao(),
        )
        return Triple(session, ingestion, overview)
    }

    @Test
    fun goldenFixtureSocialJournalDtoDecodesCleanly() {
        val raw = javaClass.classLoader.getResource("social-journal-dto.json")!!.readText()
        val decoded = ContractJson.decodeFromString<SocialJournalDto>(raw)
        val lookup = assertNotNull(decoded.lookup)
        assertEquals(3, lookup.rows.size)
        assertNull(lookup.rows[0].score)
        assertEquals(0, lookup.rows[1].score?.metrics?.total)
        assertEquals(LookupPartnerStatus.DECEASED, lookup.rows[1].partnerStatus)
        assertEquals(LookupPartnerStatus.NOT_IN_PLAY, lookup.rows[2].partnerStatus)
        assertEquals(listOf(LookupCoverageNotice.HOUSEHOLD_INCOMPLETE), lookup.coverageNotices)
    }

    @Test
    fun measuredNeutralScoresOnlyAppearWithStructuralTiesAndRemainDirected() = runTest {
        val directory = Files.createTempDirectory("world-lookup-scores").toFile()
        val diagnostics = SqlDiagnostics(BundledSQLiteDriver())
        val db = openHeroAiDatabase(directory.resolve("memory.db").absolutePath, diagnostics)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
            )
            val processor = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(), familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(), heroDirectoryDao = db.heroDirectoryDao(),
            )
            val proofs = ScenarioProofStore()
            val overview = SocialOverviewService.fromDatabase(db, session, tx, proofs)
            val explicitOverview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                db.playerCrushDao(), db.socialBondDao(), db.familyEvidenceDao(),
                scenarioProfileProvider = proofs::profileFor,
                organizationEvidenceDao = db.organizationEvidenceDao(), heroDirectoryDao = db.heroDirectoryDao(),
                bondEvidenceDao = db.bondEvidenceDao(), heroIdentityDao = db.heroIdentityDao(),
            )
            val withoutCrushAndBondEvidence = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(), organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val date = GameDate(190, 3, 1)
            val key = session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION,
                    campaign = CampaignRef(playerId, ScenarioId("score-scenario"), "Player", 155),
                    currentDate = date, playerHero = HeroRef(playerId, "Player"), sessionEpoch = 1L,
                ),
            ).campaignKey
            val scores = listOf(-50, -49, 0, 40, 99, 100, null)
            val partnersByKind = listOf("family", "clan", "household", "untied").associateWith { kind ->
                scores.associateWith { HeroId("$kind-$it") }
            }
            val family = partnersByKind.getValue("family").values
            val clan = partnersByKind.getValue("clan").values
            val retainers = partnersByKind.getValue("household").values.toSet()
            val roster = partnersByKind.values.flatMap { it.values }.map { partner ->
                val nativeFamily = if (partner in family) NativeFamilySnapshot(fathers = setOf(playerId)) else null
                HeroSnapshot(partner, partner.value, nativeSocial = nativeFamily?.let { NativeSocialSnapshot(liveFamily = it) })
            } + HeroSnapshot(playerId, "Player")
            processor.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(DayTickEvent(
                        date, roster,
                        liveClans = mapOf(ClanId("clan") to NativeClanSnapshot(playerId, clan.toSet() + playerId)),
                        playerHousehold = NativeHouseholdSnapshot(playerId, retainerHeroIds = retainers),
                    )),
                ),
            )
            val measured = partnersByKind.values.flatMap { scoresByHero ->
                scoresByHero.mapNotNull { (points, id) ->
                    points?.let {
                        val pair = HeroPair.of(playerId, id)
                        RelationshipEntity(
                            key.value, pair.heroA.value, pair.heroB.value, date.gameDay,
                            favor = if (playerId == pair.heroA) it else 0,
                            favorBToA = if (playerId == pair.heroB) it else 0,
                        )
                    }
                }
            }
            db.relationshipDao().upsertAll(measured)
            val rows = assertNotNull(overview.journal(key.value, 1L, playerId).lookup).rows.associateBy { it.partner.heroId }
            for ((kind, ids) in partnersByKind) {
                for ((points, id) in ids) {
                    if (kind == "untied" && points != -50 && points != 100) {
                        assertNull(rows[id], "Neutral or missing score should not create row for $id")
                    } else {
                        val row = assertNotNull(rows[id], "Missing eligible row for $id")
                        assertEquals(points, row.score?.metrics?.total)
                    }
                }
            }

            val child = partnersByKind.getValue("family").getValue(40)
            val reverse = assertNotNull(overview.journal(key.value, 1L, child).lookup)
            assertEquals(0, reverse.rows.single { it.partner.heroId == playerId }.score?.metrics?.total)
            for (subject in listOf(playerId, child)) {
                val productionCounts = SqlStatementCounts()
                val explicitCounts = SqlStatementCounts()
                val controlCounts = SqlStatementCounts()
                val actual = diagnostics.measure(productionCounts) { overview.journal(key.value, 1L, subject) }
                val explicit = diagnostics.measure(explicitCounts) { explicitOverview.journal(key.value, 1L, subject) }
                diagnostics.measure(controlCounts) { withoutCrushAndBondEvidence.journal(key.value, 1L, subject) }
                assertEquals(explicit, actual)
                assertEquals(explicitCounts.reads, productionCounts.reads)
                for (table in listOf("player_crushes", "bond_evidence_edges")) {
                    assertEquals(explicitCounts.readsFrom(table), productionCounts.readsFrom(table))
                    assertEquals(0, controlCounts.readsFrom(table))
                    assertTrue(productionCounts.readsFrom(table) > 0)
                }
                assertEquals(0, productionCounts.readsFrom("bond_evidence_coverage"))
            }
            val loader = WorldContextLoader(db.familyEvidenceDao(), db.organizationEvidenceDao(), db.heroDirectoryDao(), db.relationshipDao())
            tx.inTransaction {
                val world = loader.lookup(key.value, date.gameDay, playerId, emptyMap(), "score-scenario", null)
                val forward = world.relationship(playerId, child)
                assertSame(forward, world.relationship(playerId, child))
                val backwards = world.relationship(child, playerId)
                assertEquals(40, forward.score?.metrics?.total)
                assertEquals(0, backwards.score?.metrics?.total)
                assertEquals(playerId.value, backwards.family?.heroBId)
                assertEquals(1, world.pairHits)
                assertEquals(2, world.pairMisses)
                val cold = loader.lookup(key.value, date.gameDay, child, emptyMap(), "score-scenario", null)
                assertEquals(backwards, cold.relationship(child, playerId))
            }

            val canonical = HeroPair.of(playerId, child)
            val sameDay = measured.single { it.heroAId == canonical.heroA.value && it.heroBId == canonical.heroB.value }
            val changed = if (playerId == canonical.heroA) sameDay.copy(favor = 55) else sameDay.copy(favorBToA = 55)
            db.relationshipDao().upsert(changed)

            suspend fun readFromAnotherTransaction(): PairRelationship = tx.inTransaction {
                val world = loader.lookup(key.value, date.gameDay, playerId, emptyMap(), "score-scenario", null)
                val current = world.relationship(playerId, child)
                assertEquals(0, world.pairHits)
                assertEquals(1, world.pairMisses)
                current
            }
            val readerA = async { readFromAnotherTransaction() }
            val readerB = async { readFromAnotherTransaction() }
            val currentA = readerA.await()
            val currentB = readerB.await()
            assertEquals(55, currentA.score?.metrics?.total)
            assertEquals(currentA, currentB)
            assertNotSame(currentA, currentB)
        } finally {
            db.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun unscoredSharedParentSiblingCertaintyAndReverseChildNeutrality() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-family").toFile()
        val dbFile = File(dir, "memory.db")
        val db = openHeroAiDatabase(dbFile.absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(playerId, ScenarioId("s190"), "Cao Cao", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(playerId, "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey
            val childA = HeroId("hero_a")
            val childB = HeroId("hero_b")
            val childC = HeroId("hero_c")
            val childReverse = HeroId("hero_rev")
            val fatherDead = HeroId("hero_father_dead")
            val mother1 = HeroId("hero_mother_1")
            val mother2 = HeroId("hero_mother_2")
            val unknownParent = HeroId("hero_unknown_parent")

            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key,
                    sessionEpoch = 1L,
                    batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(playerId, "Cao Cao"),
                                HeroSnapshot(
                                    childA, "Child A",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(fathers = setOf(fatherDead), mothers = setOf(mother1)),
                                    ),
                                ),
                                HeroSnapshot(
                                    childB, "Child B",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(fathers = setOf(fatherDead)),
                                    ),
                                ),
                                HeroSnapshot(
                                    childC, "Child C",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(fathers = setOf(fatherDead), mothers = setOf(mother2)),
                                    ),
                                ),
                                HeroSnapshot(
                                    unknownParent, "Mystery Parent",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(children = setOf(childReverse)),
                                    ),
                                ),
                                HeroSnapshot(childReverse, "Reverse Child"),
                            ),
                            referencedHeroNames = mapOf(
                                fatherDead to "Late Father",
                                mother1 to "Mother One",
                                mother2 to "Mother Two",
                            ),
                            deceasedHeroIds = setOf(fatherDead),
                        ),
                    ),
                ),
            )

            // Child A -> Child B: shared deceased father, mother unknown on B => unresolved sibling (siblingCertainty = null), score = null
            val viewA = overview.journal(key.value, 1L, childA).lookup!!
            val rowAB = viewA.rows.first { it.partner.heroId == childB }
            assertNull(rowAB.score)
            assertEquals(setOf(LookupFilter.FAMILY), rowAB.filters)
            val sibAB = rowAB.facts.single()
            assertEquals(LookupFactCode.SIBLING, sibAB.code)
            assertNull(sibAB.siblingCertainty)

            // Child A -> Child C: shared father + distinct mothers => HALF sibling
            val rowAC = viewA.rows.first { it.partner.heroId == childC }
            assertEquals(LookupSiblingCertainty.HALF, rowAC.facts.single().siblingCertainty)

            // Child A -> Late Father: preserved in hero_directory as DECEASED even without score!
            val rowFather = viewA.rows.first { it.partner.heroId == fatherDead }
            assertEquals("Late Father", rowFather.partner.name)
            assertEquals(LookupPartnerStatus.DECEASED, rowFather.partnerStatus)
            assertEquals(LookupFactCode.FATHER, rowFather.facts.single().code)
            assertNull(rowFather.score)

            // Child A -> Mother One: preserved in hero_directory as NOT_IN_PLAY (for internal graph)
            // and hidden from Lookup rows under M2 Hero Lifecycle D9-D15.
            assertEquals(
                LookupPartnerStatus.NOT_IN_PLAY,
                db.heroDirectoryDao().findLatestAt(key.value, GameDate(190, 3, 2).gameDay).single { it.heroId == mother1.value }.status,
            )
            assertTrue(viewA.rows.none { it.partner.heroId == mother1 })

            // Reverse child-only record: Reverse Child viewing Mystery Parent keeps neutral PARENT role
            val viewRev = overview.journal(key.value, 1L, childReverse).lookup!!
            val rowParent = viewRev.rows.single { it.partner.heroId == unknownParent }
            assertEquals(LookupFactCode.PARENT, rowParent.facts.single().code)
            val viewParent = overview.journal(key.value, 1L, unknownParent).lookup!!
            val rowChild = viewParent.rows.single { it.partner.heroId == childReverse }
            assertEquals(LookupFactCode.CHILD, rowChild.facts.single().code)

            // Verify diff-only steady-state writes on Day 3: unchanged directory inserts 0 rows!
            val rowsWritten = HeroDirectoryRecorder.record(
                db.heroDirectoryDao(),
                key.value,
                DayTickEvent(
                    date = GameDate(190, 3, 3),
                    heroes = listOf(
                        HeroSnapshot(playerId, "Cao Cao"),
                        HeroSnapshot(childA, "Child A"),
                        HeroSnapshot(childB, "Child B"),
                        HeroSnapshot(childC, "Child C"),
                        HeroSnapshot(unknownParent, "Mystery Parent"),
                        HeroSnapshot(childReverse, "Reverse Child"),
                    ),
                    referencedHeroNames = mapOf(
                        fatherDead to "Late Father",
                        mother1 to "Mother One",
                        mother2 to "Mother Two",
                    ),
                    deceasedHeroIds = setOf(fatherDead),
                ),
            )
            assertEquals(0, rowsWritten.insertedRows, "Unchanged day tick must write zero hero_directory rows")
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun clanVsHouseholdFellowRetainerBorrowedLastKnownAndRewind() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-org").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(playerId, ScenarioId("s190"), "Cao Cao", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(playerId, "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey
            val xunShuang = HeroId("hero_xunshuang")
            val xunYu = HeroId("hero_xunyu")
            val xiahouYuan = HeroId("hero_xiahouyuan")
            val clanXun = ClanId("GI_XUN")
            val clanXiahou = ClanId("GI_XIAHOU")
            val clanCao = ClanId("GI_CAO")
            val heroes = listOf(
                HeroSnapshot(playerId, "Cao Cao"),
                HeroSnapshot(xunShuang, "Xun Shuang"),
                HeroSnapshot(xunYu, "Xun Yu"),
                HeroSnapshot(xiahouYuan, "Xiahou Yuan"),
            )

            // Day 1: Xun Shuang heads GI_XUN with Xun Yu; Xiahou Yuan is borrowed retainer of Cao Cao and in GI_XIAHOU;
            // Xun Yu is also Cao Cao's retainer.
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key,
                    sessionEpoch = 1L,
                    batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = heroes,
                            liveClans = mapOf(
                                clanCao to NativeClanSnapshot(headHeroId = playerId, memberHeroIds = setOf(playerId)),
                                clanXun to NativeClanSnapshot(headHeroId = xunShuang, memberHeroIds = setOf(xunShuang, xunYu)),
                                clanXiahou to NativeClanSnapshot(headHeroId = xiahouYuan, memberHeroIds = setOf(xiahouYuan)),
                            ),
                            playerHousehold = NativeHouseholdSnapshot(
                                principalHeroId = playerId,
                                retainerHeroIds = setOf(xunYu, xiahouYuan),
                                borrowedRetainerHeroIds = setOf(xiahouYuan),
                            ),
                        ),
                    ),
                ),
            )

            // 1. Cao Cao -> Xiahou Yuan: BORROWED_RETAINER (unscored -> score = null), separate clan in Details only (NOT matching CLAN filter)
            val caoView = overview.journal(key.value, 1L, playerId).lookup!!
            val xiahouRow = caoView.rows.first { it.partner.heroId == xiahouYuan }
            assertNull(xiahouRow.score)
            assertEquals(setOf(LookupFilter.HOUSEHOLD), xiahouRow.filters)
            assertEquals(
                listOf(LookupFactCode.BORROWED_RETAINER, LookupFactCode.CLAN_AFFILIATION),
                xiahouRow.facts.map { it.code },
            )
            assertEquals(clanXiahou, xiahouRow.facts[1].clanId)

            // 2. Xiahou Yuan -> Cao Cao: HOUSEHOLD_PRINCIPAL
            val xiahouView = overview.journal(key.value, 1L, xiahouYuan).lookup!!
            val principalRow = xiahouView.rows.first { it.partner.heroId == playerId }
            assertEquals(setOf(LookupFilter.HOUSEHOLD), principalRow.filters)
            assertEquals(LookupFactCode.HOUSEHOLD_PRINCIPAL, principalRow.facts.first().code)

            // 3. Xiahou Yuan <-> Xun Yu: FELLOW_RETAINER in both directions (both serve player simultaneously)
            val fellowFromXiahou = xiahouView.rows.first { it.partner.heroId == xunYu }
            assertEquals(setOf(LookupFilter.HOUSEHOLD), fellowFromXiahou.filters)
            assertEquals(LookupFactCode.FELLOW_RETAINER, fellowFromXiahou.facts.first().code)

            val xunYuView = overview.journal(key.value, 1L, xunYu).lookup!!
            val fellowFromXunYu = xunYuView.rows.first { it.partner.heroId == xiahouYuan }
            assertEquals(LookupFactCode.FELLOW_RETAINER, fellowFromXunYu.facts.first().code)

            // 4. Xun Yu <-> Xun Shuang: CLAN_HEAD / CLAN_MEMBER only (Xun Yu serving Cao Cao never makes Xun Shuang his fellow retainer!)
            val xunShuangRowFromYu = xunYuView.rows.first { it.partner.heroId == xunShuang }
            assertEquals(setOf(LookupFilter.CLAN), xunShuangRowFromYu.filters)
            assertEquals(LookupFactCode.CLAN_HEAD, xunShuangRowFromYu.facts.single().code)

            val xunShuangView = overview.journal(key.value, 1L, xunShuang).lookup!!
            val xunYuRowFromShuang = xunShuangView.rows.first { it.partner.heroId == xunYu }
            assertEquals(setOf(LookupFilter.CLAN), xunYuRowFromShuang.filters)
            assertEquals(LookupFactCode.CLAN_MEMBER, xunYuRowFromShuang.facts.single().code)

            // Day 2: Household read fails (null) -> retains BORROWED_RETAINER / FELLOW_RETAINER as LAST_KNOWN + HOUSEHOLD_INCOMPLETE
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key,
                    sessionEpoch = 1L,
                    batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 3),
                            heroes = heroes,
                            liveClans = mapOf(
                                clanCao to NativeClanSnapshot(headHeroId = playerId, memberHeroIds = setOf(playerId)),
                                clanXun to NativeClanSnapshot(headHeroId = xunShuang, memberHeroIds = setOf(xunShuang, xunYu)),
                                clanXiahou to NativeClanSnapshot(headHeroId = xiahouYuan, memberHeroIds = setOf(xiahouYuan)),
                            ),
                            playerHousehold = null,
                        ),
                    ),
                ),
            )
            val failedView = overview.journal(key.value, 1L, playerId).lookup!!
            assertTrue(LookupCoverageNotice.HOUSEHOLD_INCOMPLETE in failedView.coverageNotices)
            assertEquals(LookupFactStatus.LAST_KNOWN, failedView.rows.first { it.partner.heroId == xiahouYuan }.facts.first().status)

            // Day 3: Complete household read omits Xiahou Yuan -> ends Xiahou Yuan's service & fellow retainer link, clan survives
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key,
                    sessionEpoch = 1L,
                    batchSequence = 3L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 4),
                            heroes = heroes,
                            liveClans = mapOf(
                                clanCao to NativeClanSnapshot(headHeroId = playerId, memberHeroIds = setOf(playerId)),
                                clanXun to NativeClanSnapshot(headHeroId = xunShuang, memberHeroIds = setOf(xunShuang, xunYu)),
                                clanXiahou to NativeClanSnapshot(headHeroId = xiahouYuan, memberHeroIds = setOf(xiahouYuan)),
                            ),
                            playerHousehold = NativeHouseholdSnapshot(
                                principalHeroId = playerId,
                                retainerHeroIds = setOf(xunYu),
                                borrowedRetainerHeroIds = emptySet(),
                            ),
                        ),
                    ),
                ),
            )
            val removedView = overview.journal(key.value, 1L, playerId).lookup!!
            assertFalse(removedView.rows.any { it.partner.heroId == xiahouYuan })
            assertFalse(overview.journal(key.value, 1L, xunYu).lookup!!.rows.any { it.partner.heroId == xiahouYuan })
            // Xun Yu <-> Xun Shuang clan tie survives independently
            assertTrue(overview.journal(key.value, 1L, xunYu).lookup!!.rows.any { it.partner.heroId == xunShuang })

            // Rewind to Day 1 (190-03-02): restores Xiahou Yuan borrowed retainer and fellow retainer link!
            session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(playerId, ScenarioId("s190"), "Cao Cao", 155),
                    currentDate = GameDate(190, 3, 2),
                    playerHero = HeroRef(playerId, "Cao Cao"),
                    sessionEpoch = 2L,
                ),
            )
            val rewoundView = overview.journal(key.value, 2L, playerId).lookup!!
            val restoredXiahou = rewoundView.rows.first { it.partner.heroId == xiahouYuan }
            assertEquals(LookupFactCode.BORROWED_RETAINER, restoredXiahou.facts.first().code)
            assertEquals(LookupFactStatus.ACTIVE, restoredXiahou.facts.first().status)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun curatedCaoPiAndCaoRenReverseHistoricalAttributionMaternalExceptionAndNoPlaceholders() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-curated").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            var profile: io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot? =
                CaoTestData.verifiedCaoProfile()
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
                scenarioProfileProvider = { _, _, _ -> profile },
            )
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(HeroId(CaoTestData.CAO_CAO_ID), ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(HeroId(CaoTestData.CAO_CAO_ID), "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey.value
            val caoPi = HeroId(CaoTestData.CAO_PI_ID)
            val caoRen = HeroId(CaoTestData.CAO_REN_ID)
            val maternalChild = HeroId("hero_mat_child")
            val maternalMom = HeroId("hero_mat_mom")
            val maternalGrandpa = HeroId("hero_mat_gp")
            val maternalGreatGrandpa = HeroId("hero_mat_ggp")
            val maternalGreatUncle = HeroId("hero_mat_gu")
            val maternalParentCousin = HeroId("hero_mat_pc")

            db.bridgeSessionDao().upsert(
                db.bridgeSessionDao().requireSession(1L, key).copy(
                    latestRosterJson = ContractJson.encodeToString(
                        mapOf(
                            CaoTestData.CAO_CAO_ID to "Cao Cao",
                            CaoTestData.CAO_PI_ID to "Cao Pi",
                            CaoTestData.CAO_REN_ID to "Cao Ren",
                            maternalChild.value to "Maternal Child",
                            maternalMom.value to "Maternal Mom",
                            maternalGrandpa.value to "Maternal Grandpa",
                            maternalGreatGrandpa.value to "Maternal Great-Grandpa",
                            maternalGreatUncle.value to "Maternal Great-Uncle",
                            maternalParentCousin.value to "Maternal Parent Cousin",
                        ),
                    ),
                ),
            )
            db.familyEvidenceDao().insertEdges(
                CaoTestData.vanillaCaoAnchorEdges(key) + listOf(
                    FamilyEvidenceEdgeEntity(campaignKey = key, ownerId = caoPi.value, targetId = CaoTestData.CAO_CAO_ID, source = FamilyEvidenceSource.SCENARIO, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
                    // Maternal first-cousin-once-removed (5 hops through mother): allowed for proposals, MUST still show in Lookup!
                    FamilyEvidenceEdgeEntity(campaignKey = key, ownerId = maternalChild.value, targetId = maternalMom.value, source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.MOTHERS, role = FamilyEdgeRole.MOTHER, observedDay = 1),
                    FamilyEvidenceEdgeEntity(campaignKey = key, ownerId = maternalMom.value, targetId = maternalGrandpa.value, source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
                    FamilyEvidenceEdgeEntity(campaignKey = key, ownerId = maternalGrandpa.value, targetId = maternalGreatGrandpa.value, source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
                    FamilyEvidenceEdgeEntity(campaignKey = key, ownerId = maternalGreatUncle.value, targetId = maternalGreatGrandpa.value, source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
                    FamilyEvidenceEdgeEntity(campaignKey = key, ownerId = maternalParentCousin.value, targetId = maternalGreatUncle.value, source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
                ),
            )

            // Cao Pi -> Cao Ren: PARENT_FIRST_COUSIN with CURATED_HISTORICAL attribution, zero placeholders!
            val piView = overview.journal(key, 1L, caoPi).lookup!!
            assertTrue(piView.rows.none { CuratedGenealogyCatalogue.isPlaceholderId(it.partner.heroId.value) })
            val renRow = piView.rows.first { it.partner.heroId == caoRen }
            val piToRenFact = renRow.facts.first { it.category == LookupFactCategory.FAMILY }
            assertEquals(LookupFactCode.PARENT_FIRST_COUSIN, piToRenFact.code)
            assertEquals(FamilyEvidenceSource.CURATED_HISTORICAL, piToRenFact.source)

            // Reverse: Cao Ren -> Cao Pi: FIRST_COUSIN_CHILD with CURATED_HISTORICAL attribution
            val renView = overview.journal(key, 1L, caoRen).lookup!!
            val piRow = renView.rows.first { it.partner.heroId == caoPi }
            val renToPiFact = piRow.facts.first { it.category == LookupFactCategory.FAMILY }
            assertEquals(LookupFactCode.FIRST_COUSIN_CHILD, renToPiFact.code)
            assertEquals(FamilyEvidenceSource.CURATED_HISTORICAL, renToPiFact.source)

            // Invalidate profile -> curated ancestry disappears cleanly
            profile = null
            val unverifiedPiView = overview.journal(key, 1L, caoPi).lookup!!
            assertFalse(unverifiedPiView.rows.any { it.partner.heroId == caoRen })

            // Maternal first cousin once removed still appears in Lookup with MATERNAL lineage and LIVE source
            val matView = overview.journal(key, 1L, maternalChild).lookup!!
            val matCousinRow = matView.rows.first { it.partner.heroId == maternalParentCousin }
            val matFact = matCousinRow.facts.single()
            assertEquals(LookupFactCode.PARENT_FIRST_COUSIN, matFact.code)
            assertEquals(LookupLineage.MATERNAL, matFact.lineage)
            assertEquals(FamilyEvidenceSource.LIVE, matFact.source)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun scenarioOnlyClanStaysInDetailsAndQuarantinedLegacyBloodNeverResurrects() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-quarantine-scenario").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                bondEvidenceDao = db.bondEvidenceDao(),
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                bondEvidenceDao = db.bondEvidenceDao(),
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(playerId, ScenarioId("s190"), "Cao Cao", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(playerId, "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey
            val heroSworn = HeroId("hero_sworn")
            val heroScenarioOnly = HeroId("hero_scen_only")
            val heroDisputedFather1 = HeroId("hero_f1")
            val heroDisputedFather2 = HeroId("hero_f2")
            val clanScenario = ClanId("GI_SCEN")

            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key,
                    sessionEpoch = 1L,
                    batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(playerId, "Cao Cao"),
                                HeroSnapshot(heroSworn, "Sworn Peer"),
                                HeroSnapshot(heroScenarioOnly, "Scenario Only Peer"),
                                HeroSnapshot(heroDisputedFather1, "Father One"),
                                HeroSnapshot(heroDisputedFather2, "Father Two"),
                            ),
                            scenarioClans = mapOf(
                                clanScenario to NativeClanSnapshot(
                                    memberHeroIds = setOf(playerId, heroSworn, heroScenarioOnly),
                                ),
                            ),
                        ),
                    ),
                ),
            )

            // Sworn bond (not blood) with heroSworn
            db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = key.value,
                    heroAId = minOf(playerId.value, heroSworn.value),
                    heroBId = maxOf(playerId.value, heroSworn.value),
                    bondType = BondType.SWORN_BOND,
                    status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.NATIVE,
                    startedDay = 1,
                ),
            )
            // Quarantine conflict: two competing fathers for playerId
            db.familyEvidenceDao().insertEdges(
                listOf(
                    FamilyEvidenceEdgeEntity(campaignKey = key.value, ownerId = playerId.value, targetId = heroDisputedFather1.value, source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 2),
                    FamilyEvidenceEdgeEntity(campaignKey = key.value, ownerId = playerId.value, targetId = heroDisputedFather2.value, source = FamilyEvidenceSource.SCENARIO, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 2),
                ),
            )

            val view = overview.journal(key.value, 1L, playerId).lookup!!
            // Scenario-only clan peer WITHOUT any other tie cannot create a row by itself
            assertFalse(view.rows.any { it.partner.heroId == heroScenarioOnly })
            // Sworn peer IS visible via SWORN_BOND (never FAMILY), and carries AT_SCENARIO_START clan tie in Details only (never CLAN filter)
            val swornRow = view.rows.first { it.partner.heroId == heroSworn }
            assertEquals(setOf(LookupFilter.BONDS), swornRow.filters)
            assertEquals(LookupFactCode.SWORN_BOND, swornRow.facts[0].code)
            assertEquals(LookupFactCode.CLANMATE, swornRow.facts[1].code)
            assertEquals(LookupFactStatus.AT_SCENARIO_START, swornRow.facts[1].status)
            // Quarantined competing father never appears in FAMILY.
            assertFalse(view.rows.any { it.partner.heroId == heroDisputedFather1 && LookupFilter.FAMILY in it.filters })
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun largeRosterProjectionRemainsFastUnderBoundedNeighborhood() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-perf").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(playerId, ScenarioId("s190"), "Cao Cao", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(playerId, "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey
            // 600 heroes, 60 clans (10 per clan), family links across the roster
            val heroes = (1..600).map { i ->
                val id = if (i == 1) playerId else HeroId("hero_%04d".format(i))
                val fatherId = if (i > 20 && i % 3 == 0) HeroId("hero_%04d".format(i - 20)) else null
                HeroSnapshot(
                    heroId = id,
                    name = "Officer $i",
                    nativeSocial = fatherId?.let {
                        NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(it)))
                    },
                )
            }
            val liveClans = (0 until 60).associate { c ->
                val members = (1..10).map { m ->
                    val idx = c * 10 + m
                    if (idx == 1) playerId else HeroId("hero_%04d".format(idx))
                }
                ClanId("GI_%03d".format(c)) to NativeClanSnapshot(
                    headHeroId = members.first(),
                    memberHeroIds = members.toSet(),
                )
            }
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key,
                    sessionEpoch = 1L,
                    batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = heroes,
                            liveClans = liveClans,
                            playerHousehold = NativeHouseholdSnapshot(
                                principalHeroId = playerId,
                                retainerHeroIds = setOf(HeroId("hero_0015"), HeroId("hero_0025")),
                                borrowedRetainerHeroIds = setOf(HeroId("hero_0025")),
                            ),
                        ),
                    ),
                ),
            )

            // Warm once, then measure 10 projections on 600-hero campaign.
            val first = overview.journal(key.value, 1L, playerId).lookup!!
            assertTrue(first.rows.size >= 11) // 9 clanmates + 2 retainers
            var totalMs = 0L
            repeat(10) {
                totalMs += measureTimeMillis {
                    val res = overview.journal(key.value, 1L, playerId).lookup!!
                    assertEquals(first.rows.size, res.rows.size)
                }
            }
            val avgMs = totalMs / 10.0
            println("PERF_REPORT: 600-hero SocialLookup average = ${"%.2f".format(avgMs)} ms (rows=${first.rows.size})")
            assertTrue(avgMs < 250.0, "Bounded SocialLookup projection took too long: ${avgMs}ms")
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun staleBorrowedDoesNotJoinNewRetainer() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f1-stale-borrowed").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val p = HeroId("hero_p")
            val a = HeroId("hero_a")
            val b = HeroId("hero_b")
            val clan = ClanId("GI_SHARED")
            val heroes = listOf(HeroSnapshot(p, "P"), HeroSnapshot(a, "A"), HeroSnapshot(b, "B"))
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s190"), "P", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey

            // Day 1: regular = {A}, borrowed = {A}
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = heroes,
                            playerHousehold = NativeHouseholdSnapshot(p, retainerHeroIds = setOf(a), borrowedRetainerHeroIds = setOf(a)),
                        ),
                    ),
                ),
            )
            // Day 2: regular = {B}, borrowed = null (A lingers only in unavailable borrowed slot)
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 3),
                            heroes = heroes,
                            playerHousehold = NativeHouseholdSnapshot(p, retainerHeroIds = setOf(b), borrowedRetainerHeroIds = null),
                        ),
                    ),
                ),
            )

            val viewA = overview.journal(key.value, 1L, a).lookup!!
            assertFalse(viewA.rows.any { it.partner.heroId == b })
            val viewB = overview.journal(key.value, 1L, b).lookup!!
            assertFalse(viewB.rows.any { it.partner.heroId == a })
            assertEquals(LookupFactCode.HOUSEHOLD_PRINCIPAL, viewB.rows.single { it.partner.heroId == p }.facts.single().code)

            // Day 3: Adding shared live clan lets A and B see each other via Clan only (no Household fact or filter)
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 3L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 4),
                            heroes = heroes,
                            liveClans = mapOf(clan to NativeClanSnapshot(headHeroId = a, memberHeroIds = setOf(a, b))),
                            playerHousehold = NativeHouseholdSnapshot(p, retainerHeroIds = setOf(b), borrowedRetainerHeroIds = null),
                        ),
                    ),
                ),
            )
            val clanViewA = overview.journal(key.value, 1L, a).lookup!!
            val rowAB = clanViewA.rows.single { it.partner.heroId == b }
            assertEquals(setOf(LookupFilter.CLAN), rowAB.filters)
            assertEquals(listOf(LookupFactCode.CLAN_MEMBER), rowAB.facts.map { it.code })
            val clanViewB = overview.journal(key.value, 1L, b).lookup!!
            val rowBA = clanViewB.rows.single { it.partner.heroId == a }
            assertEquals(setOf(LookupFilter.CLAN), rowBA.filters)
            assertEquals(listOf(LookupFactCode.CLAN_HEAD), rowBA.facts.map { it.code })
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun confirmedPeersSurviveOnlyUntilKnownExit() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f1-peers-lifecycle").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val p = HeroId("hero_p")
            val a = HeroId("hero_a")
            val b = HeroId("hero_b")
            val heroes = listOf(HeroSnapshot(p, "P"), HeroSnapshot(a, "A"), HeroSnapshot(b, "B"))
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s190"), "P", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey

            // Day 1: regular = {A, B}, borrowed = null -> ACTIVE (borrowed slot unavailable doesn't degrade regular peers)
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = heroes,
                            playerHousehold = NativeHouseholdSnapshot(p, retainerHeroIds = setOf(a, b), borrowedRetainerHeroIds = null),
                        ),
                    ),
                ),
            )
            val d1A = overview.journal(key.value, 1L, a).lookup!!
            assertEquals(LookupFactStatus.ACTIVE, d1A.rows.single { it.partner.heroId == b }.facts.single().status)

            // Day 2: regular = null -> LAST_KNOWN + HOUSEHOLD_INCOMPLETE
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 3),
                            heroes = heroes,
                            playerHousehold = NativeHouseholdSnapshot(p, retainerHeroIds = null, borrowedRetainerHeroIds = null),
                        ),
                    ),
                ),
            )
            val d2A = overview.journal(key.value, 1L, a).lookup!!
            assertEquals(LookupFactStatus.LAST_KNOWN, d2A.rows.single { it.partner.heroId == b }.facts.single().status)
            assertTrue(LookupCoverageNotice.HOUSEHOLD_INCOMPLETE in d2A.coverageNotices)

            // Day 3: regular = {B} -> link ends
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 3L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 4),
                            heroes = heroes,
                            playerHousehold = NativeHouseholdSnapshot(p, retainerHeroIds = setOf(b), borrowedRetainerHeroIds = emptySet()),
                        ),
                    ),
                ),
            )
            assertFalse(overview.journal(key.value, 1L, a).lookup!!.rows.any { it.partner.heroId == b })
            assertFalse(overview.journal(key.value, 1L, b).lookup!!.rows.any { it.partner.heroId == a })

            // Rewind to Day 1 -> ACTIVE again
            session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s190"), "P", 155),
                    currentDate = GameDate(190, 3, 2),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 2L,
                ),
            )
            assertEquals(LookupFactStatus.ACTIVE, overview.journal(key.value, 2L, a).lookup!!.rows.single { it.partner.heroId == b }.facts.single().status)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun missingPartnerFatherMarksOnlyDependentSiblingStale() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f2-partner-missing").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val p = HeroId("hero_p")
            val a = HeroId("hero_a")
            val b = HeroId("hero_b")
            val f = HeroId("hero_f")
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s190"), "P", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey

            // Day 1: A and B both declare father F
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(p, "P"),
                                HeroSnapshot(f, "F"),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = emptySet(), children = emptySet(), siblings = emptyMap()))),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = emptySet(), children = emptySet(), siblings = emptyMap()))),
                            ),
                        ),
                    ),
                ),
            )
            // Day 2: A still declares F, B's fathers slot becomes null (UNAVAILABLE)
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 3),
                            heroes = listOf(
                                HeroSnapshot(p, "P"),
                                HeroSnapshot(f, "F"),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = emptySet(), children = emptySet(), siblings = emptyMap()))),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = null, mothers = emptySet(), children = emptySet(), siblings = emptyMap()))),
                            ),
                        ),
                    ),
                ),
            )

            val viewA = overview.journal(key.value, 1L, a).lookup!!
            val factAB = viewA.rows.single { it.partner.heroId == b }.facts.single()
            assertEquals(LookupFactCode.SIBLING, factAB.code)
            assertEquals(LookupFactStatus.LAST_KNOWN, factAB.status)
            assertNull(factAB.siblingCertainty)
            assertEquals(listOf(LookupCoverageNotice.FAMILY_INCOMPLETE), viewA.coverageNotices)
            val factAF = viewA.rows.single { it.partner.heroId == f }.facts.single()
            assertEquals(LookupFactCode.FATHER, factAF.code)
            assertEquals(LookupFactStatus.ACTIVE, factAF.status)

            val viewB = overview.journal(key.value, 1L, b).lookup!!
            val factBA = viewB.rows.single { it.partner.heroId == a }.facts.single()
            assertEquals(LookupFactCode.SIBLING, factBA.code)
            assertEquals(LookupFactStatus.LAST_KNOWN, factBA.status)
            assertNull(factBA.siblingCertainty)
            assertEquals(listOf(LookupCoverageNotice.FAMILY_INCOMPLETE), viewB.coverageNotices)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun freshAlternativeAndRecovery() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f2-recovery").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val p = HeroId("hero_p")
            val a = HeroId("hero_a")
            val b = HeroId("hero_b")
            val f = HeroId("hero_f")
            val m = HeroId("hero_m")
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s190"), "P", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey

            // Variant 1: Shared father F + shared mother M, then B.FATHERS becomes null -> SIBLING stays ACTIVE via M,
            // but FULL certainty degrades to null + FAMILY_INCOMPLETE because B.FATHERS is unavailable.
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(p, "P"), HeroSnapshot(f, "F"), HeroSnapshot(m, "M"),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = setOf(m)))),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = setOf(m)))),
                            ),
                        ),
                    ),
                ),
            )
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 3),
                            heroes = listOf(
                                HeroSnapshot(p, "P"), HeroSnapshot(f, "F"), HeroSnapshot(m, "M"),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = setOf(m)))),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = null, mothers = setOf(m)))),
                            ),
                        ),
                    ),
                ),
            )
            val v1 = overview.journal(key.value, 1L, a).lookup!!
            val v1Fact = v1.rows.single { it.partner.heroId == b }.facts.single()
            assertEquals(LookupFactCode.SIBLING, v1Fact.code)
            assertEquals(LookupFactStatus.ACTIVE, v1Fact.status)
            assertNull(v1Fact.siblingCertainty)
            assertEquals(listOf(LookupCoverageNotice.FAMILY_INCOMPLETE), v1.coverageNotices)

            // Variant 2: B.FATHERS recovers = {F} -> FULL restored, no coverage notice
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 3L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 4),
                            heroes = listOf(
                                HeroSnapshot(p, "P"), HeroSnapshot(f, "F"), HeroSnapshot(m, "M"),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = setOf(m)))),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = setOf(m)))),
                            ),
                        ),
                    ),
                ),
            )
            val v2 = overview.journal(key.value, 1L, a).lookup!!
            val v2Fact = v2.rows.single { it.partner.heroId == b }.facts.single()
            assertEquals(LookupFactStatus.ACTIVE, v2Fact.status)
            assertEquals(LookupSiblingCertainty.FULL, v2Fact.siblingCertainty)
            assertTrue(v2.coverageNotices.isEmpty())

            // Variant 3: B.FATHERS = {} and B.MOTHERS = {} -> sibling tie removed cleanly
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 4L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 5),
                            heroes = listOf(
                                HeroSnapshot(p, "P"), HeroSnapshot(f, "F"), HeroSnapshot(m, "M"),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = setOf(m)))),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = emptySet(), mothers = emptySet()))),
                            ),
                        ),
                    ),
                ),
            )
            assertFalse(overview.journal(key.value, 1L, a).lookup!!.rows.any { it.partner.heroId == b })
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun coverageFollowsOriginalOwner() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f2-owner").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val p = HeroId("hero_p")
            val a = HeroId("hero_a")
            val mid = HeroId("hero_mid")
            val gp = HeroId("hero_gp")
            val unrelated = HeroId("hero_unrelated")
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s190"), "P", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey

            // Day 1: A -> mid (FATHER), gp -> mid (CHILD, reverse step owned by gp!)
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(p, "P"),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(mid)))),
                                HeroSnapshot(gp, "GP", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = setOf(mid)))),
                                HeroSnapshot(unrelated, "Unrelated", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(p)))),
                            ),
                        ),
                    ),
                ),
            )
            // Day 2: Only unrelated's fathers slot is unavailable -> A -> GP stays ACTIVE with NO notice for A!
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 3),
                            heroes = listOf(
                                HeroSnapshot(p, "P"),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(mid)))),
                                HeroSnapshot(gp, "GP", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = setOf(mid)))),
                                HeroSnapshot(unrelated, "Unrelated", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = null))),
                            ),
                        ),
                    ),
                ),
            )
            val cleanView = overview.journal(key.value, 1L, a).lookup!!
            assertFalse(cleanView.rows.any { it.partner.heroId == mid }) // mid is outside directory -> hidden intermediary never leaked
            val gpClean = cleanView.rows.single { it.partner.heroId == gp }.facts.single()
            assertEquals(LookupFactCode.GRANDPARENT, gpClean.code)
            assertEquals(LookupFactStatus.ACTIVE, gpClean.status)
            assertTrue(cleanView.coverageNotices.isEmpty())

            // Day 3: gp.CHILDREN becomes unavailable (original owner of the reverse edge!) -> A -> GP becomes LAST_KNOWN + FAMILY_INCOMPLETE
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 3L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 4),
                            heroes = listOf(
                                HeroSnapshot(p, "P"),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(mid)))),
                                HeroSnapshot(gp, "GP", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = null))),
                                HeroSnapshot(unrelated, "Unrelated", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(p)))),
                            ),
                        ),
                    ),
                ),
            )
            val staleView = overview.journal(key.value, 1L, a).lookup!!
            assertFalse(staleView.rows.any { it.partner.heroId == mid })
            val gpStale = staleView.rows.single { it.partner.heroId == gp }.facts.single()
            assertEquals(LookupFactCode.GRANDPARENT, gpStale.code)
            assertEquals(LookupFactStatus.LAST_KNOWN, gpStale.status)
            assertEquals(listOf(LookupCoverageNotice.FAMILY_INCOMPLETE), staleView.coverageNotices)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun directBrotherAndSharedFatherYieldOneFact() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f4-dedup").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val p = HeroId("hero_p")
            val a = HeroId("hero_a")
            val b = HeroId("hero_b")
            val c = HeroId("hero_c")
            val f = HeroId("hero_f")
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s190"), "P", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey

            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(p, "P"), HeroSnapshot(f, "F"),
                                HeroSnapshot(
                                    a, "A",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(
                                            fathers = setOf(f),
                                            siblings = mapOf(b to SiblingRole.BROTHER, c to SiblingRole.SISTER),
                                        ),
                                    ),
                                ),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                                HeroSnapshot(c, "C", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                            ),
                        ),
                    ),
                ),
            )

            val viewA = overview.journal(key.value, 1L, a).lookup!!
            val factAB = viewA.rows.single { it.partner.heroId == b }.facts.single()
            assertEquals(LookupFactCode.BROTHER, factAB.code)
            assertEquals(LookupFactStatus.ACTIVE, factAB.status)
            assertNull(factAB.siblingCertainty)

            val factAC = viewA.rows.single { it.partner.heroId == c }.facts.single()
            assertEquals(LookupFactCode.SISTER, factAC.code)
            assertEquals(LookupFactStatus.ACTIVE, factAC.status)
            assertNull(factAC.siblingCertainty)

            // Reverse direction B -> A has no explicit forward sibling role -> stays neutral SIBLING
            val viewB = overview.journal(key.value, 1L, b).lookup!!
            val factBA = viewB.rows.single { it.partner.heroId == a }.facts.single()
            assertEquals(LookupFactCode.SIBLING, factBA.code)
            assertEquals(LookupFactStatus.ACTIVE, factBA.status)
            assertNull(factBA.siblingCertainty)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun distinctRolesAndCertaintySurviveMerge() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f4-certainty-clan").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val p = HeroId("hero_p")
            val a = HeroId("hero_a")
            val b = HeroId("hero_b")
            val c = HeroId("hero_c")
            val f = HeroId("hero_f")
            val m1 = HeroId("hero_m1")
            val m2 = HeroId("hero_m2")
            val clan = ClanId("GI_1")
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s190"), "P", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey

            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(p, "P"), HeroSnapshot(f, "F"), HeroSnapshot(m1, "M1"), HeroSnapshot(m2, "M2"),
                                HeroSnapshot(
                                    a, "A",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(
                                            fathers = setOf(f),
                                            mothers = setOf(m1),
                                            siblings = mapOf(b to SiblingRole.BROTHER, c to SiblingRole.SISTER),
                                        ),
                                    ),
                                ),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = setOf(m1)))),
                                HeroSnapshot(c, "C", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = setOf(m2)))),
                            ),
                            liveClans = mapOf(clan to NativeClanSnapshot(headHeroId = a, memberHeroIds = setOf(a, b, c))),
                        ),
                    ),
                ),
            )

            val viewA = overview.journal(key.value, 1L, a).lookup!!
            val rowAB = viewA.rows.single { it.partner.heroId == b }
            assertEquals(setOf(LookupFilter.FAMILY, LookupFilter.CLAN), rowAB.filters)
            assertEquals(listOf(LookupFactCode.BROTHER, LookupFactCode.CLAN_MEMBER), rowAB.facts.map { it.code })
            assertEquals(LookupSiblingCertainty.FULL, rowAB.facts[0].siblingCertainty)

            val rowAC = viewA.rows.single { it.partner.heroId == c }
            assertEquals(setOf(LookupFilter.FAMILY, LookupFilter.CLAN), rowAC.filters)
            assertEquals(listOf(LookupFactCode.SISTER, LookupFactCode.CLAN_MEMBER), rowAC.facts.map { it.code })
            assertEquals(LookupSiblingCertainty.HALF, rowAC.facts[0].siblingCertainty)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun staleBrotherDoesNotOverrideCurrentSibling() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f2-f4-stale-brother").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val p = HeroId("hero_p")
            val a = HeroId("hero_a")
            val b = HeroId("hero_b")
            val f = HeroId("hero_f")
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s190"), "P", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey

            // Day 1: A declares father F + explicit BROTHER B; B declares father F
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(p, "P"), HeroSnapshot(f, "F"),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), siblings = mapOf(b to SiblingRole.BROTHER)))),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                            ),
                        ),
                    ),
                ),
            )
            // Day 2: A's SIBLINGS slot becomes null (stale), but shared father F is still fresh!
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 3),
                            heroes = listOf(
                                HeroSnapshot(p, "P"), HeroSnapshot(f, "F"),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), siblings = null))),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                            ),
                        ),
                    ),
                ),
            )

            val viewA = overview.journal(key.value, 1L, a).lookup!!
            val factAB = viewA.rows.single { it.partner.heroId == b }.facts.single()
            assertEquals(LookupFactCode.SIBLING, factAB.code)
            assertEquals(LookupFactStatus.ACTIVE, factAB.status)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    // ---- F2a regressions ----

    @Test
    fun reverseChildCannotRefreshStaleParentRole() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f2a-reverse-child").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val p = HeroId("hero_p")
            val b = HeroId("hero_b")
            val f = HeroId("hero_f")
            val m = HeroId("hero_m")
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s190"), "P", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey

            // Day 1: B declares F as father and M as mother; F and M declare B as child.
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(p, "P"),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = setOf(m)))),
                                HeroSnapshot(f, "F", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = setOf(b)))),
                                HeroSnapshot(m, "M", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = setOf(b)))),
                            ),
                        ),
                    ),
                ),
            )
            // Day 2: B.fathers = null and B.mothers = null, while F.children and M.children still have B.
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 3),
                            heroes = listOf(
                                HeroSnapshot(p, "P"),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = null, mothers = null))),
                                HeroSnapshot(f, "F", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = setOf(b)))),
                                HeroSnapshot(m, "M", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = setOf(b)))),
                            ),
                        ),
                    ),
                ),
            )

            val viewB = overview.journal(key.value, 1L, b).lookup!!
            val factBF = viewB.rows.single { it.partner.heroId == f }.facts.single()
            assertEquals(LookupFactCode.PARENT, factBF.code)
            assertEquals(LookupFactStatus.ACTIVE, factBF.status)
            val factBM = viewB.rows.single { it.partner.heroId == m }.facts.single()
            assertEquals(LookupFactCode.PARENT, factBM.code)
            assertEquals(LookupFactStatus.ACTIVE, factBM.status)
            assertEquals(listOf(LookupCoverageNotice.FAMILY_INCOMPLETE), viewB.coverageNotices)

            val viewF = overview.journal(key.value, 1L, f).lookup!!
            val factFB = viewF.rows.single { it.partner.heroId == b }.facts.single()
            assertEquals(LookupFactCode.CHILD, factFB.code)
            assertEquals(LookupFactStatus.ACTIVE, factFB.status)

            // Day 3: B.fathers and B.mothers read cleanly again -> restore FATHER / MOTHER.
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 3L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 4),
                            heroes = listOf(
                                HeroSnapshot(p, "P"),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = setOf(m)))),
                                HeroSnapshot(f, "F", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = setOf(b)))),
                                HeroSnapshot(m, "M", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = setOf(b)))),
                            ),
                        ),
                    ),
                ),
            )
            val restoredB = overview.journal(key.value, 1L, b).lookup!!
            assertEquals(LookupFactCode.FATHER, restoredB.rows.single { it.partner.heroId == f }.facts.single().code)
            assertEquals(LookupFactCode.MOTHER, restoredB.rows.single { it.partner.heroId == m }.facts.single().code)
            assertTrue(restoredB.coverageNotices.isEmpty())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun lineageNeedsFreshRole() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f2a-lineage").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val p = HeroId("hero_p")
            val b = HeroId("hero_b")
            val f = HeroId("hero_f")
            val g = HeroId("hero_g")
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s190"), "P", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey

            // Day 1: B -> F (father), F -> B (child), F -> G (father).
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(p, "P"),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                                HeroSnapshot(f, "F", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(g), children = setOf(b)))),
                                HeroSnapshot(g, "G"),
                            ),
                        ),
                    ),
                ),
            )
            // Day 2: B.fathers = null, F.children still has B -> B->G is GRANDPARENT ACTIVE with lineage == null.
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 3),
                            heroes = listOf(
                                HeroSnapshot(p, "P"),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = null))),
                                HeroSnapshot(f, "F", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(g), children = setOf(b)))),
                                HeroSnapshot(g, "G"),
                            ),
                        ),
                    ),
                ),
            )
            val viewB2 = overview.journal(key.value, 1L, b).lookup!!
            val factBG2 = viewB2.rows.single { it.partner.heroId == g }.facts.single()
            assertEquals(LookupFactCode.GRANDPARENT, factBG2.code)
            assertEquals(LookupFactStatus.ACTIVE, factBG2.status)
            assertNull(factBG2.lineage)
            assertEquals(listOf(LookupCoverageNotice.FAMILY_INCOMPLETE), viewB2.coverageNotices)

            // Day 3: F.children = null as well -> entire B-F link is stale -> B->G becomes LAST_KNOWN.
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 3L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 4),
                            heroes = listOf(
                                HeroSnapshot(p, "P"),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = null))),
                                HeroSnapshot(f, "F", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(g), children = null))),
                                HeroSnapshot(g, "G"),
                            ),
                        ),
                    ),
                ),
            )
            val viewB3 = overview.journal(key.value, 1L, b).lookup!!
            val factBG3 = viewB3.rows.single { it.partner.heroId == g }.facts.single()
            assertEquals(LookupFactCode.GRANDPARENT, factBG3.code)
            assertEquals(LookupFactStatus.LAST_KNOWN, factBG3.status)
            assertEquals(listOf(LookupCoverageNotice.FAMILY_INCOMPLETE), viewB3.coverageNotices)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun freshRoleFromAnotherSourceWins() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f2a-other-source").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val p = HeroId("hero_p")
            val b = HeroId("hero_b")
            val f = HeroId("hero_f")
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s190"), "P", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey

            // Day 1: B declares F in both LIVE and SCENARIO fathers; F declares B in LIVE children.
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(p, "P"),
                                HeroSnapshot(
                                    b, "B",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(fathers = setOf(f)),
                                        scenarioFamily = NativeFamilySnapshot(fathers = setOf(f)),
                                    ),
                                ),
                                HeroSnapshot(f, "F", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = setOf(b)))),
                            ),
                        ),
                    ),
                ),
            )
            // Day 2: B.liveFamily.fathers = null, but B.scenarioFamily.fathers still confirms F.
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 3),
                            heroes = listOf(
                                HeroSnapshot(p, "P"),
                                HeroSnapshot(
                                    b, "B",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(fathers = null),
                                        scenarioFamily = NativeFamilySnapshot(fathers = setOf(f)),
                                    ),
                                ),
                                HeroSnapshot(f, "F", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = setOf(b)))),
                            ),
                        ),
                    ),
                ),
            )
            val viewB2 = overview.journal(key.value, 1L, b).lookup!!
            val factBF2 = viewB2.rows.single { it.partner.heroId == f }.facts.single()
            assertEquals(LookupFactCode.FATHER, factBF2.code)
            assertEquals(LookupFactStatus.ACTIVE, factBF2.status)
            assertEquals(FamilyEvidenceSource.SCENARIO, factBF2.source)

            // Day 3: Empty set confirms slot ended (no longer unavailable) -> scenario still keeps FATHER, then rewind to Day 1 restores LIVE.
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 3L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 4),
                            heroes = listOf(
                                HeroSnapshot(p, "P"),
                                HeroSnapshot(
                                    b, "B",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(fathers = emptySet()),
                                        scenarioFamily = NativeFamilySnapshot(fathers = emptySet()),
                                    ),
                                ),
                                HeroSnapshot(f, "F", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = emptySet()))),
                            ),
                        ),
                    ),
                ),
            )
            val viewB3 = overview.journal(key.value, 1L, b).lookup!!
            assertFalse(viewB3.rows.any { it.partner.heroId == f })

            // Rewind back to Day 1 (190-3-2) restores LIVE FATHER.
            session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s190"), "P", 155),
                    currentDate = GameDate(190, 3, 2),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 2L,
                ),
            )
            val rewoundB = overview.journal(key.value, 2L, b).lookup!!
            val factRewound = rewoundB.rows.single { it.partner.heroId == f }.facts.single()
            assertEquals(LookupFactCode.FATHER, factRewound.code)
            assertEquals(FamilyEvidenceSource.LIVE, factRewound.source)

            // Another campaign does not inherit B->F.
            val otherSync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s194"), "P", 155),
                    currentDate = GameDate(194, 1, 1),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 3L,
                ),
            )
            val otherView = overview.journal(otherSync.campaignKey.value, 3L, b).lookup!!
            assertTrue(otherView.rows.isEmpty())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    // ---- F4a regressions ----

    @Test
    fun staleSiblingWithLegacyRowStaysNeutral() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f4a-stale-legacy").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                bondEvidenceDao = db.bondEvidenceDao(),
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                bondEvidenceDao = db.bondEvidenceDao(),
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val p = HeroId("hero_p")
            val a = HeroId("hero_a")
            val b = HeroId("hero_b")
            val c = HeroId("hero_c")
            val f = HeroId("hero_f")
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s190"), "P", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey

            // Day 1: A, B, C share father F; A declares BROTHER B and SISTER C.
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(p, "P"), HeroSnapshot(f, "F"),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), siblings = mapOf(b to SiblingRole.BROTHER, c to SiblingRole.SISTER)))),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                                HeroSnapshot(c, "C", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                            ),
                        ),
                    ),
                ),
            )
            // Stale siblings without fresh explicit edge stay neutral (no legacy blood fallback).
            db.relationshipDao().upsert(
                RelationshipEntity(
                    campaignKey = key.value, heroAId = a.value, heroBId = b.value, gameDay = 1,
                ),
            )

            // Day 2: A.siblings = null (stale), shared father F still fresh.
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 3),
                            heroes = listOf(
                                HeroSnapshot(p, "P"), HeroSnapshot(f, "F"),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), siblings = null))),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                                HeroSnapshot(c, "C", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                            ),
                        ),
                    ),
                ),
            )

            val viewA = overview.journal(key.value, 1L, a).lookup!!
            val factAB = viewA.rows.single { it.partner.heroId == b }.facts.single()
            assertEquals(LookupFactCode.SIBLING, factAB.code)
            assertEquals(LookupFactStatus.ACTIVE, factAB.status)
            assertNull(factAB.siblingCertainty)

            val factAC = viewA.rows.single { it.partner.heroId == c }.facts.single()
            assertEquals(LookupFactCode.SIBLING, factAC.code)
            assertEquals(LookupFactStatus.ACTIVE, factAC.status)
            assertNull(factAC.siblingCertainty)

            // B -> A never inherits A's explicit role.
            val viewB = overview.journal(key.value, 1L, b).lookup!!
            val factBA = viewB.rows.single { it.partner.heroId == a }.facts.single()
            assertEquals(LookupFactCode.SIBLING, factBA.code)
            assertEquals(LookupFactStatus.ACTIVE, factBA.status)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun freshSiblingRestoresExplicitRole() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f4a-restore").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val p = HeroId("hero_p")
            val a = HeroId("hero_a")
            val b = HeroId("hero_b")
            val f = HeroId("hero_f")
            val m = HeroId("hero_m")
            val clan = ClanId("GI_CLAN")
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s190"), "P", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey

            // Day 1: A & B share father F and mother M, plus explicit BROTHER B.
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(p, "P"), HeroSnapshot(f, "F"), HeroSnapshot(m, "M"),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = setOf(m), siblings = mapOf(b to SiblingRole.BROTHER)))),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = setOf(m)))),
                            ),
                        ),
                    ),
                ),
            )
            // Day 2: Stale siblings -> neutral SIBLING FULL.
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 3),
                            heroes = listOf(
                                HeroSnapshot(p, "P"), HeroSnapshot(f, "F"), HeroSnapshot(m, "M"),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = setOf(m), siblings = null))),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = setOf(m)))),
                            ),
                        ),
                    ),
                ),
            )
            // Day 3: Re-confirm BROTHER + add real shared LIVE clan -> exactly 2 facts (BROTHER FULL + CLAN_MEMBER).
            ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 3L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 4),
                            heroes = listOf(
                                HeroSnapshot(p, "P"), HeroSnapshot(f, "F"), HeroSnapshot(m, "M"),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = setOf(m), siblings = mapOf(b to SiblingRole.BROTHER)))),
                                HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f), mothers = setOf(m)))),
                            ),
                            liveClans = mapOf(clan to NativeClanSnapshot(headHeroId = a, memberHeroIds = setOf(a, b))),
                        ),
                    ),
                ),
            )
            val viewA = overview.journal(key.value, 1L, a).lookup!!
            val factsAB = viewA.rows.single { it.partner.heroId == b }.facts
            assertEquals(2, factsAB.size)
            val familyFact = factsAB.single { it.category == LookupFactCategory.FAMILY }
            assertEquals(LookupFactCode.BROTHER, familyFact.code)
            assertEquals(LookupFactStatus.ACTIVE, familyFact.status)
            assertEquals(LookupSiblingCertainty.FULL, familyFact.siblingCertainty)
            assertEquals(LookupFactCode.CLAN_MEMBER, factsAB.single { it.category == LookupFactCategory.CLAN }.code)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun legacyOnlySaveKeepsDirectedRole() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f4a-legacy-only").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                bondEvidenceDao = db.bondEvidenceDao(),
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val p = HeroId("hero_p")
            val a = HeroId("hero_a")
            val b = HeroId("hero_b")
            val sync = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(p, ScenarioId("s190"), "P", 155),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(p, "P"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey

            // No family graph edges at all; UNVERIFIED legacy mutable bond never displays as ACTIVE in Lookup (D16/C06).
            db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = key.value, heroAId = a.value, heroBId = b.value,
                    bondType = BondType.SWORN_BOND, status = SocialBondStatus.UNVERIFIED,
                    source = SocialBondSource.LEGACY, startedDay = 1,
                ),
            )

            val viewA = overview.journal(key.value, 1L, a).lookup!!
            assertTrue(viewA.rows.isEmpty())
            val viewB = overview.journal(key.value, 1L, b).lookup!!
            assertTrue(viewB.rows.isEmpty())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }
}
