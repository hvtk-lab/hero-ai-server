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
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeClanSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeHouseholdSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.explainAffiliations
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.model.EvidenceCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationScope
import io.github.hvtklab.heroai.server.infra.database.HeroAiDatabase
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.dao.OrganizationEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.OrganizationEvidenceSnapshot
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceEdgeEntity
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
        val principal = HeroId("principal-P")
        val key = withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, start, playerHeroId = principal)
            val request = batch.copy(campaignKey = key)
            val accepted = services.ingestion.process(request)
            // Repeat delivery is idempotent across both edges and coverage.
            assertEquals(accepted, services.ingestion.process(request))

            val dao = db.organizationEvidenceDao()
            val householdOrg = playerHouseholdOrgId(principal.value)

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
            val departedAt101 = dao.explainAffiliations(
                key.value, 101, "departed-D",
                organizationScope = OrganizationScope.PLAYER_HOUSEHOLD,
                organizationId = householdOrg,
            )
            assertTrue(departedAt101.affiliations.any { it.role == OrganizationEdgeRole.HOUSEHOLD_RETAINER })
            assertEquals(
                EvidenceCoverageStatus.UNAVAILABLE,
                departedAt101.coverage.single { it.slot == OrganizationEvidenceSlot.HOUSEHOLD_RETAINERS }.status,
            )

            // Day 102: complete household read closed departed-D and borrowed-B; borrowed-B remains in live GI1001!
            val departedAt102 = dao.explainAffiliations(
                key.value, 102, "departed-D",
                organizationScope = OrganizationScope.PLAYER_HOUSEHOLD,
                organizationId = householdOrg,
            )
            assertTrue(departedAt102.affiliations.isEmpty())
            assertEquals(
                EvidenceCoverageStatus.PRESENT,
                departedAt102.coverage.single { it.slot == OrganizationEvidenceSlot.HOUSEHOLD_RETAINERS }.status,
            )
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
            val householdOrg = playerHouseholdOrgId(principal.value)

            // Reload preserves day 102 state.
            assertTrue(dao.explainAffiliations(key.value, 102, "departed-D").affiliations.none {
                it.organizationScope == OrganizationScope.PLAYER_HOUSEHOLD
            })

            // Separate campaign sharing identical hero IDs is isolated.
            val otherKey = services.sync(2, start, scenario = "other-scenario", playerHeroId = principal)
            assertTrue(dao.explainAffiliations(otherKey.value, 100, "borrowed-B").affiliations.isEmpty())

            // Rewind primary campaign to day 100 returns coherent reopened edges and day 100 PRESENT coverage.
            assertEquals(key, services.sync(3, start, playerHeroId = principal))
            val reopened = dao.explainAffiliations(
                key.value, 100, "departed-D",
                organizationScope = OrganizationScope.PLAYER_HOUSEHOLD,
                organizationId = householdOrg,
            )
            assertTrue(reopened.affiliations.any { it.role == OrganizationEdgeRole.HOUSEHOLD_RETAINER })
            assertEquals(
                EvidenceCoverageStatus.PRESENT,
                reopened.coverage.single { it.slot == OrganizationEvidenceSlot.HOUSEHOLD_RETAINERS }.status,
            )
            assertTrue(dao.findEdgeHistoryByHero(key.value, "departed-D").all { it.endedDay == null })
        }
    }

    @Test
    fun zhengHunK19RefusalRepeatedCaptureCaoRostersK9AndXuShuXunYuF2() = databaseTest { path ->
        val caoCao = HeroId("WJ10001")
        val caoSong = HeroId("WJ10104")
        val zhengHun = HeroId("WJ1027515")
        val zhengMao = HeroId("WJ1027615")
        val xuShu = HeroId("WJ_XUSHU")
        val xunYu = HeroId("WJ10082")
        val zhengClan = ClanId("GI101415")
        val caoPeiClan = ClanId("GI100715")
        val householdOrg = playerHouseholdOrgId(caoCao.value)
        val day100 = start
        val day105 = GameDate(0, 4, 12)
        val day110 = GameDate(0, 4, 17)
        val day111 = GameDate(0, 4, 18)
        val day115 = GameDate(0, 4, 22)
        val day120 = GameDate(0, 4, 27)
        val day125 = GameDate(0, 5, 2)

        val key = withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, day100, playerHeroId = caoCao)
            val dao = db.organizationEvidenceDao()

            // F2: Never-observed household returns empty affiliations and empty coverage (no claim of absence).
            val neverObserved = dao.explainAffiliations(
                key.value, 99, xunYu.value,
                organizationScope = OrganizationScope.PLAYER_HOUSEHOLD,
                organizationId = householdOrg,
            )
            assertTrue(neverObserved.affiliations.isEmpty())
            assertTrue(neverObserved.coverage.isEmpty())

            // Day 100 (K19 refusal checkpoint + K9 separate Cao rosters + K16-K17 Xu Shu & Xun Yu):
            // Zheng Hun heads GI101415 and refused invitation (absent from playerHousehold, no oath).
            services.ingestion.process(
                replay().copy(
                    campaignKey = key,
                    batchSequence = 1,
                    events = listOf(
                        DayTickEvent(
                            date = day100,
                            heroes = listOf(
                                HeroSnapshot(caoCao, "Cao Cao"),
                                HeroSnapshot(zhengHun, "Zheng Hun"),
                                HeroSnapshot(
                                    xunYu, "Xun Yu",
                                    nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(caoCao))),
                                ),
                            ),
                            scenarioClans = mapOf(
                                zhengClan to NativeClanSnapshot(memberHeroIds = setOf(zhengHun, zhengMao)),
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

            // F2: Complete list includes Xun Yu -> active edge and PRESENT coverage.
            val xunAt100 = dao.explainAffiliations(
                key.value, 100, xunYu.value,
                organizationScope = OrganizationScope.PLAYER_HOUSEHOLD,
                organizationId = householdOrg,
            )
            assertEquals(1, xunAt100.affiliations.size)
            assertEquals(
                EvidenceCoverageStatus.PRESENT,
                xunAt100.coverage.single { it.slot == OrganizationEvidenceSlot.HOUSEHOLD_RETAINERS }.status,
            )

            // Day 105 (K19 still-available oath prompt checkpoint): still no roster admission or oath.
            services.ingestion.process(
                replay().copy(
                    campaignKey = key,
                    batchSequence = 2,
                    events = listOf(
                        DayTickEvent(
                            date = day105,
                            heroes = listOf(HeroSnapshot(caoCao, "Cao Cao"), HeroSnapshot(zhengHun, "Zheng Hun")),
                            // F1 Server replay check: unavailable scenario clan member slot preserves prior scenario edge.
                            scenarioClans = mapOf(zhengClan to NativeClanSnapshot(memberHeroIds = null)),
                            liveClans = mapOf(
                                zhengClan to NativeClanSnapshot(headHeroId = zhengHun, memberHeroIds = setOf(zhengHun, zhengMao)),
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
            assertTrue(dao.findEdgeHistoryByHero(key.value, zhengHun.value).none { it.role == OrganizationEdgeRole.HOUSEHOLD_RETAINER })
            assertTrue(
                dao.explainAffiliations(key.value, 105, zhengHun.value, OrganizationScope.CLAN, zhengClan.value)
                    .affiliations.any { it.source == OrganizationEvidenceSource.SCENARIO && it.role == OrganizationEdgeRole.CLAN_MEMBER },
            )

            // Day 110 (K19 admission + K18 Xun Yu omitted): Zheng Hun enters playerHousehold with Sworn oath,
            // live GI101415 read unavailable (null), and Xun Yu omitted from complete retainer list while staying Sworn.
            val day110Batch = replay().copy(
                campaignKey = key,
                batchSequence = 3,
                events = listOf(
                    DayTickEvent(
                        date = day110,
                        heroes = listOf(
                            HeroSnapshot(
                                zhengHun, "Zheng Hun",
                                nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(caoCao))),
                            ),
                            HeroSnapshot(
                                xunYu, "Xun Yu",
                                nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(caoCao))),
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
            services.ingestion.process(day110Batch)
            // Duplicate batch delivery.
            services.ingestion.process(day110Batch)
            // Fresh batch on day 111 with unchanged membership must NOT insert a second admission row.
            services.ingestion.process(
                day110Batch.copy(
                    batchSequence = 4,
                    events = listOf((day110Batch.events.single() as DayTickEvent).copy(date = day111)),
                ),
            )

            assertEquals(1, dao.findEdgeHistoryByHero(key.value, zhengHun.value).count { it.role == OrganizationEdgeRole.HOUSEHOLD_RETAINER })
            val zhengAt110 = dao.explainAffiliations(key.value, 110, zhengHun.value)
            assertTrue(zhengAt110.affiliations.any { it.organizationId == zhengClan.value && it.role == OrganizationEdgeRole.CLAN_HEAD })

            // F2: Complete list has only Xu Shu & Zheng Hun -> no active edge for Xun Yu + PRESENT coverage for roster!
            val xunAt110 = dao.explainAffiliations(
                key.value, 110, xunYu.value,
                organizationScope = OrganizationScope.PLAYER_HOUSEHOLD,
                organizationId = householdOrg,
            )
            assertTrue(xunAt110.affiliations.isEmpty())
            assertEquals(
                EvidenceCoverageStatus.PRESENT,
                xunAt110.coverage.single { it.slot == OrganizationEvidenceSlot.HOUSEHOLD_RETAINERS }.status,
            )
            assertEquals(BondType.SWORN_BOND, db.socialBondDao().findByHero(key.value, xunYu.value).single().bondType)

            // Day 115 (F2 failed read after confirmed membership): retainer read null -> Zheng Hun retained + UNAVAILABLE coverage.
            services.ingestion.process(
                replay().copy(
                    campaignKey = key,
                    batchSequence = 5,
                    events = listOf(
                        DayTickEvent(
                            date = day115,
                            heroes = listOf(HeroSnapshot(caoCao, "Cao Cao")),
                            playerHousehold = NativeHouseholdSnapshot(caoCao, retainerHeroIds = null, borrowedRetainerHeroIds = null),
                        ),
                    ),
                ),
            )
            val zhengAt115 = dao.explainAffiliations(
                key.value, 115, zhengHun.value,
                organizationScope = OrganizationScope.PLAYER_HOUSEHOLD,
                organizationId = householdOrg,
            )
            assertEquals(1, zhengAt115.affiliations.size)
            assertEquals(
                EvidenceCoverageStatus.UNAVAILABLE,
                zhengAt115.coverage.single { it.slot == OrganizationEvidenceSlot.HOUSEHOLD_RETAINERS }.status,
            )

            // Day 120: complete GI101415 read omits Zheng Hun (Zheng Mao head) and complete empty scenario GI101415 closes scenario edge.
            services.ingestion.process(
                replay().copy(
                    campaignKey = key,
                    batchSequence = 6,
                    events = listOf(
                        DayTickEvent(
                            date = day120,
                            heroes = listOf(HeroSnapshot(caoCao, "Cao Cao")),
                            scenarioClans = mapOf(zhengClan to NativeClanSnapshot(memberHeroIds = emptySet())),
                            liveClans = mapOf(zhengClan to NativeClanSnapshot(headHeroId = zhengMao, memberHeroIds = setOf(zhengMao))),
                            playerHousehold = NativeHouseholdSnapshot(caoCao, retainerHeroIds = setOf(xuShu, zhengHun)),
                        ),
                    ),
                ),
            )
            assertTrue(dao.explainAffiliations(key.value, 120, zhengHun.value).affiliations.none { it.organizationScope == OrganizationScope.CLAN })

            // Day 125 (F2 complete empty household list): no active edge for Xun Yu + EMPTY coverage.
            services.ingestion.process(
                replay().copy(
                    campaignKey = key,
                    batchSequence = 7,
                    events = listOf(
                        DayTickEvent(
                            date = day125,
                            heroes = listOf(HeroSnapshot(caoCao, "Cao Cao")),
                            playerHousehold = NativeHouseholdSnapshot(caoCao, retainerHeroIds = emptySet(), borrowedRetainerHeroIds = emptySet()),
                        ),
                    ),
                ),
            )
            val xunAt125 = dao.explainAffiliations(
                key.value, day125.gameDay, xunYu.value,
                organizationScope = OrganizationScope.PLAYER_HOUSEHOLD,
                organizationId = householdOrg,
            )
            assertTrue(xunAt125.affiliations.isEmpty())
            assertEquals(
                EvidenceCoverageStatus.EMPTY,
                xunAt125.coverage.single { it.slot == OrganizationEvidenceSlot.HOUSEHOLD_RETAINERS }.status,
            )
            key
        }

        // Reload confirms still exactly 1 household admission for Zheng Hun.
        withDatabase(path) { db ->
            assertEquals(1, db.organizationEvidenceDao().findEdgeHistoryByHero(key.value, zhengHun.value).count {
                it.role == OrganizationEdgeRole.HOUSEHOLD_RETAINER
            })
        }
    }

    @Test
    fun mismatchedHouseholdPrincipalPreservesExistingRetainerAndIngestsClans() = databaseTest { path ->
        val expectedPlayer = HeroId("WJ10001")
        val foreignPrincipal = HeroId("WJ99999")
        val validRetainer = HeroId("WJ_XUSHU")
        val foreignRetainer = HeroId("WJ_FOREIGN")
        val clanId = ClanId("GI1001")
        val clanHead = HeroId("WJ_HEAD")
        val day100 = start
        val day101 = GameDate(0, 4, 8)

        withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, day100, playerHeroId = expectedPlayer)
            val dao = db.organizationEvidenceDao()

            // Day 100: valid retainer recorded for expectedPlayer.
            services.ingestion.process(
                replay().copy(
                    campaignKey = key,
                    batchSequence = 1,
                    events = listOf(
                        DayTickEvent(
                            date = day100,
                            heroes = listOf(HeroSnapshot(expectedPlayer, "Cao Cao")),
                            playerHousehold = NativeHouseholdSnapshot(expectedPlayer, retainerHeroIds = setOf(validRetainer)),
                        ),
                    ),
                ),
            )

            // Day 101: stale/mismatched principal arrives alongside a valid live clan update.
            services.ingestion.process(
                replay().copy(
                    campaignKey = key,
                    batchSequence = 2,
                    events = listOf(
                        DayTickEvent(
                            date = day101,
                            heroes = listOf(HeroSnapshot(expectedPlayer, "Cao Cao")),
                            liveClans = mapOf(clanId to NativeClanSnapshot(headHeroId = clanHead, memberHeroIds = setOf(clanHead))),
                            playerHousehold = NativeHouseholdSnapshot(foreignPrincipal, retainerHeroIds = setOf(foreignRetainer)),
                        ),
                    ),
                ),
            )

            // No foreign household edges or coverage created.
            assertTrue(dao.findEdgeHistoryByHero(key.value, foreignRetainer.value).isEmpty())
            assertTrue(dao.findCoverageHistoryByOrganization(key.value, playerHouseholdOrgId(foreignPrincipal.value)).isEmpty())

            // Expected player's existing retainer is preserved with UNAVAILABLE coverage (no false departure).
            val validExplanation = dao.explainAffiliations(
                key.value, 101, validRetainer.value,
                organizationScope = OrganizationScope.PLAYER_HOUSEHOLD,
                organizationId = playerHouseholdOrgId(expectedPlayer.value),
            )
            assertEquals(1, validExplanation.affiliations.size)
            assertEquals(
                EvidenceCoverageStatus.UNAVAILABLE,
                validExplanation.coverage.single { it.slot == OrganizationEvidenceSlot.HOUSEHOLD_RETAINERS }.status,
            )

            // Independent live clan update still succeeded cleanly.
            val clanExplanation = dao.explainAffiliations(key.value, 101, clanHead.value, OrganizationScope.CLAN, clanId.value)
            assertEquals(setOf(OrganizationEdgeRole.CLAN_HEAD, OrganizationEdgeRole.CLAN_MEMBER), clanExplanation.affiliations.map { it.role }.toSet())
        }
    }

    @Test
    fun explainAffiliationsReadsEdgesAndCoverageAtomicallyViaTransactionSnapshot() = databaseTest { path ->
        val player = HeroId("WJ10001")
        withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, start, playerHeroId = player)
            val delegate = db.organizationEvidenceDao()
            var snapshotAtCalls = 0
            var snapshotByHeroCalls = 0

            val guardedDao = object : OrganizationEvidenceDao by delegate {
                override suspend fun findEdgesAt(campaignKey: String, day: Int): List<OrganizationEvidenceEdgeEntity> {
                    error("explainAffiliations must use @Transaction snapshotAt instead of direct findEdgesAt")
                }

                override suspend fun findEdgesByHeroAt(campaignKey: String, heroId: String, day: Int): List<OrganizationEvidenceEdgeEntity> {
                    error("explainAffiliations must use @Transaction snapshotByHeroAt instead of direct findEdgesByHeroAt")
                }

                override suspend fun findLatestCoverageAt(campaignKey: String, day: Int): List<OrganizationEvidenceCoverageEntity> {
                    error("explainAffiliations must use @Transaction snapshot instead of direct findLatestCoverageAt")
                }

                override suspend fun snapshotAt(campaignKey: String, day: Int): OrganizationEvidenceSnapshot {
                    snapshotAtCalls++
                    return delegate.snapshotAt(campaignKey, day)
                }

                override suspend fun snapshotByHeroAt(campaignKey: String, heroId: String, day: Int): OrganizationEvidenceSnapshot {
                    snapshotByHeroCalls++
                    return delegate.snapshotByHeroAt(campaignKey, heroId, day)
                }
            }

            guardedDao.explainAffiliations(key.value, 100)
            guardedDao.explainAffiliations(key.value, 100, player.value)
            assertEquals(1, snapshotAtCalls)
            assertEquals(1, snapshotByHeroCalls)
        }
    }

    @Test
    fun room10To11UpgradePreservesExistingDataAndRecordsOrganizations() = databaseTest { path ->
        val player = HeroId("u-player")
        val retainer = HeroId("u-retainer")
        val key = withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, start, playerHeroId = player)
            services.ingestion.process(
                replay().copy(
                    campaignKey = key,
                    events = listOf(
                        DayTickEvent(
                            start,
                            listOf(
                                HeroSnapshot(
                                    retainer, "R",
                                    nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(player))),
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
            io.github.hvtklab.heroai.server.infra.database.downgradeV13TablesToVersion(it, targetVersion = 10)
            it.execSQL("INSERT INTO special_relations (campaign_key, owner_id, partner_id, role, status, source, started_day, is_reverted) VALUES ('${key.value}', '${retainer.value}', '${player.value}', 'SWORN_BOND', 'ACTIVE', 'NATIVE', 100, 0)")
            it.execSQL("PRAGMA user_version = 10")
        }
        withDatabase(path) { db ->
            val services = Services(db)
            assertEquals(key, services.sync(2, start, playerHeroId = player))
            assertTrue(db.organizationEvidenceDao().explainAffiliations(key.value, 100).affiliations.isEmpty())
            assertEquals(BondType.SWORN_BOND, db.socialBondDao().findByHero(key.value, retainer.value).single().bondType)

            services.ingestion.process(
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
            bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(), nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
            organizationEvidenceDao = db.organizationEvidenceDao(),
        )
        val ingestion = GameEventProcessor(
            db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
            BattleBondProcessor(), DailySocialProcessor(), MonthlyDecayProcessor(), tx,
            pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
            bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(), nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
            organizationEvidenceDao = db.organizationEvidenceDao(),
        )

        suspend fun sync(
            epoch: Long,
            day: GameDate,
            scenario: String = "main",
            playerHeroId: HeroId = HeroId("player"),
        ) = session.syncSession(
            BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                campaign = CampaignRef(playerHeroId, ScenarioId(scenario), "P", 170),
                currentDate = day,
                playerHero = HeroRef(playerHeroId, "P"),
                sessionEpoch = epoch,
            ),
        ).campaignKey
    }
}
