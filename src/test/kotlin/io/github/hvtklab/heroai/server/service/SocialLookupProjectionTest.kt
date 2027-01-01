package io.github.hvtklab.heroai.server.service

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
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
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
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationStatus
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SpecialRelationEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class SocialLookupProjectionTest {
    private val playerId = HeroId("hero_caocao")

    private fun fixtureHarness(
        dbPath: String,
        profileProvider: (String) -> io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot? = { null },
    ): Triple<SessionService, EventIngestionService, SocialOverviewService> {
        val db = openHeroAiDatabase(dbPath)
        val tx = RoomTransactionRunner(db)
        val session = SessionService(
            campaignDao = db.campaignDao(),
            memoryDao = db.memoryDao(),
            relationshipDao = db.relationshipDao(),
            pendingCommandDao = db.pendingCommandDao(),
            transactionRunner = tx,
            bridgeSessionDao = db.bridgeSessionDao(),
            specialRelationDao = db.specialRelationDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
            organizationEvidenceDao = db.organizationEvidenceDao(),
            heroDirectoryDao = db.heroDirectoryDao(),
            nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
        )
        val ingestion = EventIngestionService(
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
            specialRelationDao = db.specialRelationDao(),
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
            specialRelationDao = db.specialRelationDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
            scenarioProfileProvider = profileProvider,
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
            val ingestion = EventIngestionService(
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
                BridgeSyncSessionRequest(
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

            ingestion.ingest(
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

            // Child A -> Mother One: preserved in hero_directory as NOT_IN_PLAY!
            val rowMother1 = viewA.rows.first { it.partner.heroId == mother1 }
            assertEquals(LookupPartnerStatus.NOT_IN_PLAY, rowMother1.partnerStatus)
            assertEquals(LookupFactCode.MOTHER, rowMother1.facts.single().code)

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
            assertEquals(0, rowsWritten, "Unchanged day tick must write zero hero_directory rows")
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
            val ingestion = EventIngestionService(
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
                BridgeSyncSessionRequest(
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
            ingestion.ingest(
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
            ingestion.ingest(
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
            ingestion.ingest(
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
                BridgeSyncSessionRequest(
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
                scenarioProfileProvider = { profile },
            )
            val sync = session.syncSession(
                BridgeSyncSessionRequest(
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
                specialRelationDao = db.specialRelationDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestion = EventIngestionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                specialRelationDao = db.specialRelationDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService(
                session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                specialRelationDao = db.specialRelationDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val sync = session.syncSession(
                BridgeSyncSessionRequest(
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

            ingestion.ingest(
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
            db.specialRelationDao().insertAll(
                listOf(
                    SpecialRelationEntity(
                        campaignKey = key.value,
                        ownerId = playerId.value,
                        partnerId = heroSworn.value,
                        role = SpecialRelationType.SWORN_BOND,
                        status = SpecialRelationStatus.ACTIVE,
                        startedDay = 1,
                    ),
                    // Conflicting legacy blood role pointing to disputed Father One
                    SpecialRelationEntity(
                        campaignKey = key.value,
                        ownerId = playerId.value,
                        partnerId = heroDisputedFather1.value,
                        role = SpecialRelationType.FATHER,
                        status = SpecialRelationStatus.ACTIVE,
                        startedDay = 1,
                    ),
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
            // Quarantined competing father is NEVER resurrected by legacy special_relations row!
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
            val ingestion = EventIngestionService(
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
                BridgeSyncSessionRequest(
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
            ingestion.ingest(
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
}
