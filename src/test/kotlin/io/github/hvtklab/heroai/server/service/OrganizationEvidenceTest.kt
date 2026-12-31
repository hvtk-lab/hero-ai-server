package io.github.hvtklab.heroai.server.service

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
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
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativeClanSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeHouseholdSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.explainAffiliations
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationScope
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

class OrganizationEvidenceTest {
    private val start = GameDate(0, 4, 7)

    private fun replay(): BridgeSendEventsRequest {
        val json = checkNotNull(javaClass.getResource("/organization-replay.json")).readText()
        val siblingFixture = File("../hero-ai-contract/fixtures/v1/organization-replay.json")
        if (siblingFixture.exists()) assertEquals(siblingFixture.readLines(), json.lines().dropLastWhile { it.isEmpty() })
        return ContractJson.decodeFromString(json)
    }

    @Test
    fun goldenReplayFailedReadReloadRewindAndCampaignIsolation() = databaseTest { path ->
        val batch = replay()
        val key = withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, start)
            val request = batch.copy(campaignKey = key)
            val accepted = services.ingestion.ingest(request)
            // Repeat delivery is idempotent across both edges and coverage.
            assertEquals(accepted, services.ingestion.ingest(request))

            val dao = db.organizationEvidenceDao()
            val householdOrg = playerHouseholdOrgId("principal-P")

            // Day 100: borrowed-B is concurrently in live clan GI1001 AND player household (retainer + borrowed).
            val borrowedAt100 = dao.explainAffiliations(key.value, 100, "borrowed-B")
            assertEquals(
                setOf(
                    OrganizationScope.CLAN to OrganizationEdgeRole.CLAN_MEMBER,
                    OrganizationScope.PLAYER_HOUSEHOLD to OrganizationEdgeRole.HOUSEHOLD_RETAINER,
                    OrganizationScope.PLAYER_HOUSEHOLD to OrganizationEdgeRole.BORROWED_RETAINER,
                ),
                borrowedAt100.affiliations.map { it.organizationScope to it.role }.toSet(),
            )
            assertTrue(borrowedAt100.affiliations.all { it.effectiveDay == null && it.observedDay == 100 })

            // Day 101: failed live clan + household reads recorded UNAVAILABLE without ending any prior roles.
            val departedAt101 = dao.explainAffiliations(key.value, 101, "departed-D")
            assertTrue(departedAt101.affiliations.any { it.role == OrganizationEdgeRole.HOUSEHOLD_RETAINER })
            val householdCoverage = dao.findCoverageHistoryByOrganization(key.value, householdOrg)
                .filter { it.slot == OrganizationEvidenceSlot.HOUSEHOLD_RETAINERS }
            assertEquals(
                listOf(100 to OrganizationCoverageStatus.PRESENT, 101 to OrganizationCoverageStatus.UNAVAILABLE, 102 to OrganizationCoverageStatus.PRESENT),
                householdCoverage.map { it.observedDay to it.status },
            )

            // Day 102: complete household read closed departed-D and borrowed-B; borrowed-B remains in live GI1001!
            val departedAt102 = dao.explainAffiliations(key.value, 102, "departed-D")
            assertTrue(departedAt102.affiliations.none { it.organizationScope == OrganizationScope.PLAYER_HOUSEHOLD })
            val borrowedAt102 = dao.explainAffiliations(key.value, 102, "borrowed-B")
            assertTrue(borrowedAt102.affiliations.none { it.organizationScope == OrganizationScope.PLAYER_HOUSEHOLD })
            assertTrue(borrowedAt102.affiliations.any {
                it.organizationScope == OrganizationScope.CLAN && it.organizationId == "GI1001" &&
                    it.source == OrganizationEvidenceSource.LIVE && it.role == OrganizationEdgeRole.CLAN_MEMBER
            })
            key
        }

        // Reload, verify campaign isolation with identical hero IDs, and rewind to day 100 reopening departed-D.
        withDatabase(path) { db ->
            val services = Services(db)
            val dao = db.organizationEvidenceDao()

            // Reload preserves day 102 state.
            assertTrue(dao.explainAffiliations(key.value, 102, "departed-D").affiliations.none {
                it.organizationScope == OrganizationScope.PLAYER_HOUSEHOLD
            })

            // Separate campaign sharing identical hero IDs is isolated.
            val otherKey = services.sync(2, start, "other-scenario")
            assertTrue(dao.explainAffiliations(otherKey.value, 100, "borrowed-B").affiliations.isEmpty())

            // Rewind primary campaign to day 100 reopens departed-D and borrowed-B household service.
            assertEquals(key, services.sync(3, start))
            val reopened = dao.explainAffiliations(key.value, 100, "departed-D")
            assertTrue(reopened.affiliations.any { it.role == OrganizationEdgeRole.HOUSEHOLD_RETAINER })
            assertTrue(dao.findEdgeHistoryByHero(key.value, "departed-D").all { it.endedDay == null })
        }
    }

    @Test
    fun zhengHunK19CaoRostersK9AndXuShuXunYuK16K18() = databaseTest { path ->
        val caoCao = HeroId("WJ10001")
        val caoSong = HeroId("WJ10104")
        val zhengHun = HeroId("WJ1027515")
        val zhengMao = HeroId("WJ1027615")
        val xuShu = HeroId("WJ_XUSHU")
        val xunYu = HeroId("WJ10082")
        val zhengClan = ClanId("GI101415")
        val caoPeiClan = ClanId("GI100715")
        val day100 = start
        val day110 = GameDate(0, 4, 17)
        val day120 = GameDate(0, 4, 27)

        withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, day100)
            val dao = db.organizationEvidenceDao()

            // Day 100: Zheng Hun heads GI101415; Cao Song heads GI100715; Cao Cao's personal household holds Xu Shu & Xun Yu.
            services.ingestion.ingest(
                replay().copy(
                    campaignKey = key,
                    batchSequence = 1,
                    events = listOf(
                        DayTickEvent(
                            date = day100,
                            heroes = listOf(
                                HeroSnapshot(caoCao, "Cao Cao"),
                                HeroSnapshot(
                                    xunYu, "Xun Yu",
                                    nativeSocial = NativeSocialSnapshot(specialRelations = mapOf(caoCao to SpecialRelationType.SWORN_BOND)),
                                ),
                            ),
                            liveClans = mapOf(
                                zhengClan to NativeClanSnapshot(headHeroId = zhengHun, memberHeroIds = setOf(zhengHun, zhengMao)),
                                caoPeiClan to NativeClanSnapshot(headHeroId = caoSong, memberHeroIds = setOf(caoSong, caoCao)),
                            ),
                            playerHousehold = NativeHouseholdSnapshot(
                                principalHeroId = caoCao,
                                retainerHeroIds = setOf(xuShu, xunYu),
                                borrowedRetainerHeroIds = emptySet(),
                            ),
                        ),
                    ),
                ),
            )

            // K9: Cao Cao's personal household and Cao Song's Cao clan of Pei stay strictly separate scopes.
            val allAt100 = dao.explainAffiliations(key.value, 100)
            assertEquals(
                setOf(OrganizationScope.CLAN, OrganizationScope.PLAYER_HOUSEHOLD),
                allAt100.affiliations.map { it.organizationScope }.toSet(),
            )
            assertTrue(allAt100.affiliations.any {
                it.organizationScope == OrganizationScope.CLAN && it.organizationId == caoPeiClan.value &&
                    it.heroId == caoSong.value && it.role == OrganizationEdgeRole.CLAN_HEAD
            })

            // Day 110 (K19 + K18): Zheng Hun joins Cao Cao's roster with Sworn oath, GI101415 read unavailable (null),
            // and Xun Yu is omitted from Cao Cao's complete retainer roster while staying Sworn in special_relations.
            val day110Batch = replay().copy(
                campaignKey = key,
                batchSequence = 2,
                events = listOf(
                    DayTickEvent(
                        date = day110,
                        heroes = listOf(
                            HeroSnapshot(
                                zhengHun, "Zheng Hun",
                                nativeSocial = NativeSocialSnapshot(specialRelations = mapOf(caoCao to SpecialRelationType.SWORN_BOND)),
                            ),
                            HeroSnapshot(
                                xunYu, "Xun Yu",
                                nativeSocial = NativeSocialSnapshot(specialRelations = mapOf(caoCao to SpecialRelationType.SWORN_BOND)),
                            ),
                        ),
                        liveClans = mapOf(
                            zhengClan to NativeClanSnapshot(headHeroId = null, memberHeroIds = null),
                            caoPeiClan to NativeClanSnapshot(headHeroId = caoSong, memberHeroIds = setOf(caoSong, caoCao)),
                        ),
                        playerHousehold = NativeHouseholdSnapshot(
                            principalHeroId = caoCao,
                            retainerHeroIds = setOf(xuShu, zhengHun),
                            borrowedRetainerHeroIds = emptySet(),
                        ),
                    ),
                ),
            )
            services.ingestion.ingest(day110Batch)
            // Duplicate replay does not duplicate Zheng Hun's admission.
            services.ingestion.ingest(day110Batch)

            val zhengAt110 = dao.explainAffiliations(key.value, 110, zhengHun.value)
            assertEquals(1, zhengAt110.affiliations.count { it.role == OrganizationEdgeRole.HOUSEHOLD_RETAINER })
            // Unavailable GI101415 read preserves Zheng Hun's earlier headship without inferring expulsion/dissolution.
            assertTrue(zhengAt110.affiliations.any { it.organizationId == zhengClan.value && it.role == OrganizationEdgeRole.CLAN_HEAD })
            // Xun Yu's household service ended on day 110 while his Sworn oath in special_relations remains intact.
            assertTrue(dao.explainAffiliations(key.value, 110, xunYu.value).affiliations.isEmpty())
            assertEquals(SpecialRelationType.SWORN_BOND, db.specialRelationDao().findByOwner(key.value, xunYu.value).single().role)

            // Day 120: complete GI101415 read shows Zheng Mao as new head (omitting Zheng Hun) -> closes Zheng Hun's live clan roles.
            services.ingestion.ingest(
                replay().copy(
                    campaignKey = key,
                    batchSequence = 3,
                    events = listOf(
                        DayTickEvent(
                            date = day120,
                            heroes = listOf(HeroSnapshot(caoCao, "Cao Cao")),
                            liveClans = mapOf(
                                zhengClan to NativeClanSnapshot(headHeroId = zhengMao, memberHeroIds = setOf(zhengMao)),
                            ),
                            playerHousehold = NativeHouseholdSnapshot(
                                principalHeroId = caoCao,
                                retainerHeroIds = setOf(xuShu, zhengHun),
                            ),
                        ),
                    ),
                ),
            )
            val zhengAt120 = dao.explainAffiliations(key.value, 120, zhengHun.value)
            assertTrue(zhengAt120.affiliations.none { it.organizationScope == OrganizationScope.CLAN })
            assertEquals(1, zhengAt120.affiliations.count { it.role == OrganizationEdgeRole.HOUSEHOLD_RETAINER })
            // Earlier day 100 cutoff still shows Zheng Hun as head of GI101415.
            assertTrue(dao.explainAffiliations(key.value, 100, zhengHun.value).affiliations.any { it.role == OrganizationEdgeRole.CLAN_HEAD })
        }
    }

    @Test
    fun room10To11UpgradePreservesExistingDataAndRecordsOrganizations() = databaseTest { path ->
        val player = HeroId("u-player")
        val retainer = HeroId("u-retainer")
        val key = withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, start)
            services.ingestion.ingest(
                replay().copy(
                    campaignKey = key,
                    events = listOf(
                        DayTickEvent(
                            start,
                            listOf(
                                HeroSnapshot(
                                    retainer, "R",
                                    nativeSocial = NativeSocialSnapshot(specialRelations = mapOf(player to SpecialRelationType.SWORN_BOND)),
                                ),
                            ),
                        ),
                    ),
                ),
            )
            key
        }
        BundledSQLiteDriver().open(path).use {
            it.execSQL("DROP TABLE organization_evidence_edges")
            it.execSQL("DROP TABLE organization_evidence_coverage")
            it.execSQL("PRAGMA user_version = 10")
        }
        withDatabase(path) { db ->
            val services = Services(db)
            assertEquals(key, services.sync(2, start))
            assertTrue(db.organizationEvidenceDao().explainAffiliations(key.value, 100).affiliations.isEmpty())
            assertEquals(SpecialRelationType.SWORN_BOND, db.specialRelationDao().findByOwner(key.value, retainer.value).single().role)

            services.ingestion.ingest(
                replay().copy(
                    campaignKey = key,
                    sessionEpoch = 2,
                    events = listOf(
                        DayTickEvent(
                            start,
                            listOf(HeroSnapshot(player, "P")),
                            playerHousehold = NativeHouseholdSnapshot(player, retainerHeroIds = setOf(retainer)),
                        ),
                    ),
                ),
            )
            val explained = db.organizationEvidenceDao().explainAffiliations(key.value, 100, retainer.value)
            assertEquals(OrganizationEdgeRole.HOUSEHOLD_RETAINER, explained.affiliations.single().role)
            assertNull(explained.affiliations.single().effectiveDay)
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
        val dir = Files.createTempDirectory("org-evidence").toFile()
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
            organizationEvidenceDao = db.organizationEvidenceDao(),
        )
        val ingestion = EventIngestionService(
            db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
            BattleBondProcessor(), DailySocialProcessor(), MonthlyDecayProcessor(), tx,
            pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
            specialRelationDao = db.specialRelationDao(), nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
            organizationEvidenceDao = db.organizationEvidenceDao(),
        )

        suspend fun sync(epoch: Long, day: GameDate, scenario: String = "main") = session.syncSession(
            BridgeSyncSessionRequest(
                campaign = CampaignRef(HeroId("player"), ScenarioId(scenario), "P", 170),
                currentDate = day, playerHero = HeroRef(HeroId("player"), "P"), sessionEpoch = epoch,
            ),
        ).campaignKey
    }
}
