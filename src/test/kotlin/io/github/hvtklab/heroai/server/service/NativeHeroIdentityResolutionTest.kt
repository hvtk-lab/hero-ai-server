package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.session.ContractProtocol
import io.github.hvtklab.heroai.contract.social.lookup.LookupFactCode
import io.github.hvtklab.heroai.contract.social.lookup.LookupFilter
import io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus
import io.github.hvtklab.heroai.contract.social.lookup.LookupSiblingCertainty
import io.github.hvtklab.heroai.contract.social.model.SiblingRole
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeHeroIdentitySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.ProposalEligibility
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.ProposalFamilyDecision
import io.github.hvtklab.heroai.server.domain.social.model.EvidenceCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.HeroIdentityResolver
import io.github.hvtklab.heroai.server.domain.social.model.IdentityQuarantineReason
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.infra.database.HeroAiDatabase
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class NativeHeroIdentityResolutionTest {
    private data class Env(
        val dir: File,
        val db: HeroAiDatabase,
        val tx: RoomTransactionRunner,
        val proofs: ScenarioProofStore,
        val session: SessionService,
        val processor: GameEventProcessor,
        val overview: SocialOverviewService,
    ) : AutoCloseable {
        override fun close() {
            db.close()
            dir.deleteRecursively()
        }
    }

    private fun openEnv(prefix: String): Env {
        val dir = Files.createTempDirectory(prefix).toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        val tx = RoomTransactionRunner(db)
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
            heroIdentityDao = db.heroIdentityDao(),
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
            heroIdentityDao = db.heroIdentityDao(),
            scenarioProofs = proofs,
        )
        val overview = SocialOverviewService.fromDatabase(db, session, tx, proofs)
        return Env(dir, db, tx, proofs, session, processor, overview)
    }

    private val elevenCaoPairs: List<Pair<HeroId, HeroId>> = listOf(
        HeroId("WJ1029215") to HeroId("WJ0"),   // Cao Biao
        HeroId("WJ10425") to HeroId("WJ1"),     // Cao Yu
        HeroId("WJ10966") to HeroId("WJ2"),     // Cao Xuan
        HeroId("WJ10644") to HeroId("WJ3"),     // Cao Xiong
        HeroId("WJ10817") to HeroId("WJ4"),     // Cao Ju
        HeroId("WJ10109") to HeroId("WJ5"),     // Cao Zhang
        HeroId("WJ1015515") to HeroId("WJ6"),   // Cao Hua
        HeroId("WJ1014515") to HeroId("WJ7"),   // Cao Chong
        HeroId("WJ10968") to HeroId("WJ8"),     // Cao Xian
        HeroId("WJ10112") to HeroId("WJ9"),     // Cao Zhi
        HeroId("WJ10199") to HeroId("WJ10"),    // Cao Jie
    )

    @Test
    fun i01_and_i02_caoPiLookupShowsSingleActiveCaoZhiAndReverseQueryMatches() = runBlocking {
        openEnv("f1-i01-i02").use { env ->
            val caoCao = HeroId("WJ10001")
            val bianShi = HeroId("WJ10134")
            val caoPi = HeroId("WJ10104")
            val caoZhiHist = HeroId("WJ10112")
            val caoZhiRuntime = HeroId("WJ9")
            val date = GameDate(200, 6, 14)

            val key = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(caoCao, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = date,
                    playerHero = HeroRef(caoCao, "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey

            val heroes = listOf(
                HeroSnapshot(caoCao, "Cao Cao", gender = HeroGender.MALE),
                HeroSnapshot(bianShi, "Lady Bian", gender = HeroGender.FEMALE),
                HeroSnapshot(
                    caoPi, "Cao Pi", gender = HeroGender.MALE,
                    nativeSocial = NativeSocialSnapshot(
                        scenarioFamily = NativeFamilySnapshot(
                            fathers = setOf(caoCao),
                            mothers = setOf(bianShi),
                            siblings = mapOf(caoZhiHist to SiblingRole.BROTHER),
                        ),
                        liveFamily = NativeFamilySnapshot(
                            fathers = setOf(caoCao),
                            mothers = setOf(bianShi),
                            siblings = mapOf(caoZhiHist to SiblingRole.SIBLING, caoZhiRuntime to SiblingRole.SIBLING),
                        ),
                    ),
                ),
                HeroSnapshot(
                    caoZhiRuntime, "Cao Zhi", gender = HeroGender.MALE,
                    nativeSocial = NativeSocialSnapshot(
                        liveFamily = NativeFamilySnapshot(fathers = setOf(caoCao), mothers = setOf(bianShi)),
                    ),
                ),
            )

            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = key,
                    sessionEpoch = 1L,
                    batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = date,
                            heroes = heroes,
                            referencedHeroNames = mapOf(caoZhiHist to "Cao Zhi"),
                            deceasedHeroIds = setOf(caoZhiHist),
                            heroIdentities = NativeHeroIdentitySnapshot(mapOf(caoZhiHist to caoZhiRuntime)),
                        ),
                    ),
                ),
            )

            // I01: Cao Pi's Lookup has ONE active Cao Zhi (WJ9), FULL BROTHER, no WJ10112 row, no false DECEASED.
            val piLookup = requireNotNull(env.overview.journal(key.value, 1L, caoPi).lookup)
            assertFalse(piLookup.rows.any { it.partner.heroId == caoZhiHist })
            val zhiRow = piLookup.rows.single { it.partner.heroId == caoZhiRuntime }
            assertEquals(LookupPartnerStatus.ACTIVE, zhiRow.partnerStatus)
            val siblingFact = zhiRow.facts.single { it.code == LookupFactCode.BROTHER || it.code == LookupFactCode.SIBLING }
            assertEquals(LookupFactCode.BROTHER, siblingFact.code)
            assertEquals(LookupSiblingCertainty.FULL, siblingFact.siblingCertainty)

            // I02: Querying by WJ9 and by WJ10112 returns identical canonical Lookup with Cao Pi and zero self-row.
            val byRuntime = requireNotNull(env.overview.journal(key.value, 1L, caoZhiRuntime).lookup)
            val byHistorical = requireNotNull(env.overview.journal(key.value, 1L, caoZhiHist).lookup)
            assertEquals(caoZhiRuntime, byRuntime.selectedHeroId)
            assertEquals(byRuntime, byHistorical)
            assertFalse(byRuntime.rows.any { it.partner.heroId == caoZhiRuntime || it.partner.heroId == caoZhiHist })
            assertTrue(byRuntime.rows.any { it.partner.heroId == caoPi && LookupFilter.FAMILY in it.filters })
        }
    }

    @Test
    fun i03_elevenCaoPairsCollapse37FamilyRowsTo26OrderIndependently() = runBlocking {
        suspend fun runOrder(reverse: Boolean): Int {
            openEnv("f1-i03-$reverse").use { env ->
                val caoCao = HeroId("WJ10001")
                val caoPi = HeroId("WJ10104")
                val date = GameDate(200, 6, 14)
                val key = env.session.syncSession(
                    BridgeSyncSessionRequest(
                        schemaVersion = ContractProtocol.VERSION,
                        campaign = CampaignRef(caoCao, ScenarioId("S10102"), "Cao Cao", 155),
                        currentDate = date,
                        playerHero = HeroRef(caoCao, "Cao Cao"),
                        sessionEpoch = 1L,
                    ),
                ).campaignKey

                // 15 non-aliased family members + 11 aliased siblings (22 raw IDs -> 11 canonical) = 26 canonical Family rows.
                // Without alias resolution: 15 + 22 = 37 Family rows!
                val distinctRelatives = (1..14).map { HeroId("REL_$it") } // + caoCao = 15 distinct
                val allSiblingIds = elevenCaoPairs.flatMap { listOf(it.first, it.second) } + distinctRelatives
                val baseHeroes = buildList {
                    add(HeroSnapshot(caoCao, "Cao Cao"))
                    add(
                        HeroSnapshot(
                            caoPi, "Cao Pi",
                            nativeSocial = NativeSocialSnapshot(
                                liveFamily = NativeFamilySnapshot(
                                    fathers = setOf(caoCao),
                                    siblings = allSiblingIds.associateWith { SiblingRole.SIBLING },
                                ),
                            ),
                        ),
                    )
                    for (rel in distinctRelatives) {
                        add(HeroSnapshot(rel, "Relative ${rel.value}"))
                    }
                    for ((_, run) in elevenCaoPairs) {
                        add(HeroSnapshot(run, "Child ${run.value}"))
                    }
                }
                val heroes = if (reverse) baseHeroes.reversed() else baseHeroes
                val pairs = if (reverse) elevenCaoPairs.reversed() else elevenCaoPairs
                val map = linkedMapOf<HeroId, HeroId>().apply { pairs.forEach { put(it.first, it.second) } }
                val refNames = elevenCaoPairs.associate { (hist, run) -> hist to "Child ${run.value}" }

                env.processor.process(
                    BridgeSendEventsRequest(
                        campaignKey = key,
                        sessionEpoch = 1L,
                        batchSequence = 1L,
                        events = listOf(
                            DayTickEvent(
                                date = date,
                                heroes = heroes,
                                referencedHeroNames = refNames,
                                deceasedHeroIds = elevenCaoPairs.mapTo(hashSetOf()) { it.first },
                                heroIdentities = NativeHeroIdentitySnapshot(map),
                            ),
                        ),
                    ),
                )
                val piLookup = requireNotNull(env.overview.journal(key.value, 1L, caoPi).lookup)
                val familyRows = piLookup.rows.filter { LookupFilter.FAMILY in it.filters }
                for ((hist, run) in elevenCaoPairs) {
                    assertFalse(familyRows.any { it.partner.heroId == hist }, "Historical ${hist.value} leaked")
                    assertTrue(familyRows.any { it.partner.heroId == run }, "Runtime ${run.value} missing")
                }
                return familyRows.size
            }
        }

        val forwardCount = runOrder(reverse = false)
        val reverseCount = runOrder(reverse = true)
        assertEquals(26, forwardCount)
        assertEquals(26, reverseCount)
    }

    @Test
    fun i04_i05_i06_i07_i08_crossCampaignWj0NoHeuristicsCoverageAndRewind() = runBlocking {
        openEnv("f1-i04-i08").use { env ->
            val day10 = GameDate(200, 6, 10)
            val day11 = GameDate(200, 6, 11)
            val day12 = GameDate(200, 6, 12)
            val caoCao = HeroId("WJ10001")
            val maChao = HeroId("WJ10050")
            val wj0 = HeroId("WJ0")
            val caoBiaoHist = HeroId("WJ1029215")
            val maJiHist = HeroId("WJ11049")

            // Campaign A: WJ1029215 (Cao Biao) -> WJ0.
            val keyA = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(caoCao, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = day10,
                    playerHero = HeroRef(caoCao, "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey
            // I05: Two unaliased heroes with same name and same father remain separate!
            val twin1 = HeroId("TWIN_1")
            val twin2 = HeroId("TWIN_2")
            val heroesA = listOf(
                HeroSnapshot(
                    caoCao, "Cao Cao",
                    nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = setOf(caoBiaoHist, wj0))),
                ),
                HeroSnapshot(
                    wj0, "Cao Biao",
                    nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(caoCao))),
                ),
                HeroSnapshot(twin1, "Same Name", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(caoCao)))),
                HeroSnapshot(twin2, "Same Name", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(caoCao)))),
            )
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = keyA, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = day10, heroes = heroesA,
                            referencedHeroNames = mapOf(caoBiaoHist to "Cao Biao"),
                            deceasedHeroIds = setOf(caoBiaoHist),
                            heroIdentities = NativeHeroIdentitySnapshot(mapOf(caoBiaoHist to wj0)),
                        ),
                    ),
                ),
            )

            val lookupA1 = requireNotNull(env.overview.journal(keyA.value, 1L, caoCao).lookup)
            assertEquals("Cao Biao", lookupA1.rows.single { it.partner.heroId == wj0 }.partner.name)
            assertFalse(lookupA1.rows.any { it.partner.heroId == caoBiaoHist })
            // I05: Twins without alias remain 2 distinct rows.
            assertTrue(lookupA1.rows.any { it.partner.heroId == twin1 })
            assertTrue(lookupA1.rows.any { it.partner.heroId == twin2 })

            // I06: Unavailable (null) on day11 preserves prior active alias; confirmed empty ({}) on day12 closes it.
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = keyA, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(DayTickEvent(date = day11, heroes = heroesA, deceasedHeroIds = setOf(caoBiaoHist), heroIdentities = null)),
                ),
            )
            assertEquals(1, env.db.heroIdentityDao().findAliasesAt(keyA.value, day11.gameDay).size)
            assertEquals(EvidenceCoverageStatus.UNAVAILABLE, env.db.heroIdentityDao().findLatestCoverageAt(keyA.value, day11.gameDay)?.status)

            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = keyA, sessionEpoch = 1L, batchSequence = 3L,
                    events = listOf(DayTickEvent(date = day12, heroes = heroesA, deceasedHeroIds = setOf(caoBiaoHist), heroIdentities = NativeHeroIdentitySnapshot(emptyMap()))),
                ),
            )
            assertTrue(env.db.heroIdentityDao().findAliasesAt(keyA.value, day12.gameDay).isEmpty())
            assertEquals(EvidenceCoverageStatus.EMPTY, env.db.heroIdentityDao().findLatestCoverageAt(keyA.value, day12.gameDay)?.status)

            // I08: Rewind campaign A back to day10 restores the alias and PRESENT coverage!
            env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(caoCao, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = day10,
                    playerHero = HeroRef(caoCao, "Cao Cao"),
                    sessionEpoch = 2L,
                ),
            )
            assertEquals(1, env.db.heroIdentityDao().findAliasesAt(keyA.value, day10.gameDay).size)
            assertEquals(EvidenceCoverageStatus.PRESENT, env.db.heroIdentityDao().findLatestCoverageAt(keyA.value, day10.gameDay)?.status)

            // I04: Switch to Campaign B (Ma Chao, WJ11049 -> WJ0 = Ma Ji) in the SAME DB, then back to Campaign A!
            val keyB = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(maChao, ScenarioId("S10102"), "Ma Chao", 176),
                    currentDate = day10,
                    playerHero = HeroRef(maChao, "Ma Chao"),
                    sessionEpoch = 3L,
                ),
            ).campaignKey
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = keyB, sessionEpoch = 3L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = day10,
                            heroes = listOf(
                                HeroSnapshot(maChao, "Ma Chao", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = setOf(maJiHist, wj0)))),
                                HeroSnapshot(wj0, "Ma Ji", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(maChao)))),
                            ),
                            referencedHeroNames = mapOf(maJiHist to "Ma Ji"),
                            deceasedHeroIds = setOf(maJiHist),
                            heroIdentities = NativeHeroIdentitySnapshot(mapOf(maJiHist to wj0)),
                        ),
                    ),
                ),
            )
            val lookupB = requireNotNull(env.overview.journal(keyB.value, 3L, maChao).lookup)
            assertEquals("Ma Ji", lookupB.rows.single { it.partner.heroId == wj0 }.partner.name)

            // Switch back to Campaign A -> WJ0 is still Cao Biao with zero leakage from Ma Chao.
            env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(caoCao, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = day10,
                    playerHero = HeroRef(caoCao, "Cao Cao"),
                    sessionEpoch = 4L,
                ),
            )
            val lookupABack = requireNotNull(env.overview.journal(keyA.value, 4L, caoCao).lookup)
            assertEquals("Cao Biao", lookupABack.rows.single { it.partner.heroId == wj0 }.partner.name)
            assertFalse(lookupABack.rows.any { it.partner.heroId == maJiHist })
        }
    }

    @Test
    fun i09_i10_i14_eligibilitySelfBlockCrushBlockAndDeterministicAnomalyQuarantine() = runBlocking {
        // I14: Self-map, cycle, chain, duplicate target, duplicate source, and both-active are quarantined deterministically.
        val rawAnomalies = listOf(
            "SELF" to "SELF",
            "CYC_A" to "CYC_B",
            "CYC_B" to "CYC_A",
            "CH_1" to "CH_2",
            "CH_2" to "CH_3",
            "DUP_T1" to "SHARED_R",
            "DUP_T2" to "SHARED_R",
            "DUP_H" to "R1",
            "DUP_H" to "R2",
            "BOTH_H" to "BOTH_R",
            "WJ10112" to "WJ9", // Valid entry must survive!
        )
        val r1 = HeroIdentityResolver.fromPairs(rawAnomalies, activeHeroIds = setOf("BOTH_H", "BOTH_R", "WJ9"))
        val r2 = HeroIdentityResolver.fromPairs(rawAnomalies.reversed(), activeHeroIds = setOf("BOTH_H", "BOTH_R", "WJ9"))
        assertEquals(r1.quarantined, r2.quarantined)
        assertEquals(1, r1.appliedCount)
        assertEquals("WJ9", r1.canonicalId("WJ10112"))
        assertEquals("SELF", r1.canonicalId("SELF"))
        assertTrue(r1.isQuarantined("SELF"))
        assertTrue(r1.isQuarantined("CYC_A"))
        assertTrue(r1.isQuarantined("CH_1"))
        assertTrue(r1.isQuarantined("SHARED_R"))
        assertTrue(r1.isQuarantined("DUP_H"))
        assertTrue(r1.isQuarantined("BOTH_H"))
        assertFalse(r1.isQuarantined("WJ9"))
        assertTrue(r1.quarantined.any { it.reason == IdentityQuarantineReason.SELF_MAPPING })
        assertTrue(r1.quarantined.any { it.reason == IdentityQuarantineReason.CHAIN_OR_CYCLE })
        assertTrue(r1.quarantined.any { it.reason == IdentityQuarantineReason.DUPLICATE_RUNTIME })
        assertTrue(r1.quarantined.any { it.reason == IdentityQuarantineReason.DUPLICATE_HISTORICAL })
        assertTrue(r1.quarantined.any { it.reason == IdentityQuarantineReason.BOTH_ENDPOINTS_ACTIVE })

        // I10: ProposalEligibility blocks self-proposal across alias and blocks kinship across alias; Crush blocked too.
        openEnv("f1-i10").use { env ->
            val caoCao = HeroId("WJ10001")
            val caoZhiHist = HeroId("WJ10112")
            val caoZhiRuntime = HeroId("WJ9")
            val date = GameDate(200, 6, 14)
            val key = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(caoCao, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = date,
                    playerHero = HeroRef(caoCao, "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey

            // Family edge recorded ONLY on historical ID WJ10112 (player's child list), plus collapsed self-edge WJ9 -> WJ10112!
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = date,
                            heroes = listOf(
                                HeroSnapshot(
                                    caoCao, "Cao Cao",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(children = setOf(caoZhiHist)),
                                    ),
                                ),
                                HeroSnapshot(
                                    caoZhiRuntime, "Cao Zhi",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(
                                            siblings = mapOf(caoZhiHist to SiblingRole.SIBLING), // I09: collapses to self-edge!
                                        ),
                                    ),
                                ),
                            ),
                            referencedHeroNames = mapOf(caoZhiHist to "Cao Zhi"),
                            deceasedHeroIds = setOf(caoZhiHist),
                            heroIdentities = NativeHeroIdentitySnapshot(mapOf(caoZhiHist to caoZhiRuntime)),
                        ),
                    ),
                ),
            )

            val loader = WorldContextLoader(
                env.db.familyEvidenceDao(), env.db.organizationEvidenceDao(), env.db.heroDirectoryDao(),
                env.db.relationshipDao(), socialBondDao = env.db.socialBondDao(),
                bondEvidenceDao = env.db.bondEvidenceDao(), heroIdentityDao = env.db.heroIdentityDao(),
            )
            val prepared = requireNotNull(loader.evidence(key.value, date.gameDay, "S10102", null, activeHeroIds = setOf(caoCao.value, caoZhiRuntime.value)).family)

            // Cannot propose to self via alias.
            val selfCheck = ProposalEligibility.checkByIds(caoZhiHist, caoZhiRuntime, ProposalKind.CONFESS, false, prepared)
            assertEquals(ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP, selfCheck.decision)
            assertEquals("same_hero", selfCheck.reason)

            // Kinship between player (WJ10001) and runtime WJ9 is blocked even though edge was only on WJ10112!
            val kinCheck = ProposalEligibility.checkByIds(caoCao, caoZhiRuntime, ProposalKind.CONFESS, false, prepared)
            assertEquals(ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP, kinCheck.decision)

            // Crush on WJ9 is blocked!
            assertFalse(env.overview.journal(key.value, 1L, caoZhiRuntime).canMarkCrush)
            assertNull(env.overview.setCrush(key.value, 1L, caoZhiRuntime, isCrush = true))
        }
    }

    @Test
    fun reviewR1_bothActiveDefersRepairWithoutBlockingValidSiblingRepair() = runBlocking {
        // Run with both forward and reversed roster order to prove order-independence.
        for (reverseRoster in listOf(false, true)) {
            openEnv("f1-r1-rev-$reverseRoster").use { env ->
                val p = HeroId("WJ10001")
                val h = HeroId("WJ10112")
                val r = HeroId("WJ9")
                val a = HeroId("WJ10104")
                // Independent valid control pair: C and D are direct siblings with a prohibited sworn bond.
                val c = HeroId("WJ10031")
                val d = HeroId("WJ10036")
                val date = GameDate(200, 6, 14)
                val k = env.session.syncSession(
                    BridgeSyncSessionRequest(
                        schemaVersion = ContractProtocol.VERSION,
                        campaign = CampaignRef(p, ScenarioId("S10102"), "Cao Cao", 155),
                        currentDate = date,
                        playerHero = HeroRef(p, "Cao Cao"),
                        sessionEpoch = 1L,
                    ),
                ).campaignKey
                for (seq in 1..2) {
                    val baseHeroes = listOf(
                        HeroSnapshot(p, "Cao Cao"),
                        HeroSnapshot(h, "Old"),
                        HeroSnapshot(
                            a, "Cao Pi",
                            nativeSocial = NativeSocialSnapshot(
                                liveFamily = NativeFamilySnapshot(siblings = mapOf(h to SiblingRole.BROTHER)),
                                bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(
                                    sworn = if (seq == 1) emptySet() else setOf(r),
                                ),
                            ),
                        ),
                        HeroSnapshot(
                            r, "New",
                            nativeSocial = NativeSocialSnapshot(
                                bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(
                                    sworn = if (seq == 1) emptySet() else setOf(a),
                                ),
                            ),
                        ),
                        HeroSnapshot(
                            c, "Cao Hong",
                            nativeSocial = NativeSocialSnapshot(
                                liveFamily = NativeFamilySnapshot(siblings = mapOf(d to SiblingRole.BROTHER)),
                                bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(
                                    sworn = if (seq == 1) emptySet() else setOf(d),
                                ),
                            ),
                        ),
                        HeroSnapshot(
                            d, "Cao Ren",
                            nativeSocial = NativeSocialSnapshot(
                                bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(
                                    sworn = if (seq == 1) emptySet() else setOf(c),
                                ),
                            ),
                        ),
                    )
                    val heroes = if (reverseRoster) baseHeroes.reversed() else baseHeroes
                    env.processor.process(
                        BridgeSendEventsRequest(
                            campaignKey = k, sessionEpoch = 1L, batchSequence = seq.toLong(),
                            events = listOf(
                                DayTickEvent(
                                    date = GameDate(200, 6, 13 + seq),
                                    heroes = heroes,
                                    heroIdentities = NativeHeroIdentitySnapshot(mapOf(h to r)),
                                    repairSnapshotId = "f1-review",
                                ),
                            ),
                        ),
                    )
                }
                val revokes = env.db.pendingCommandDao().findUnacked(k.value)
                    .map { decodeStoredCommand(it.payloadJson) }
                    .filterIsInstance<io.github.hvtklab.heroai.contract.command.RevokeRelationCommand>()
                val quarantinedPair = io.github.hvtklab.heroai.contract.social.model.HeroPair.of(a, r)
                val controlPair = io.github.hvtklab.heroai.contract.social.model.HeroPair.of(c, d)
                assertTrue(
                    revokes.none { it.pair == quarantinedPair },
                    "Quarantined pair $quarantinedPair must not enqueue revoke (reverse=$reverseRoster): $revokes",
                )
                assertEquals(
                    1,
                    revokes.count { it.pair == controlPair && it.relation == io.github.hvtklab.heroai.contract.social.model.BondType.SWORN_BOND },
                    "Independent valid control pair $controlPair must still enqueue revoke (reverse=$reverseRoster): $revokes",
                )
                // Active bond episode for quarantined pair must NOT be locally ended.
                val episodesAR = env.db.socialBondDao().findByPair(k.value, quarantinedPair.heroA.value, quarantinedPair.heroB.value)
                assertTrue(
                    episodesAR.any { !it.isReverted && it.status == io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus.ACTIVE },
                    "Quarantined pair's active SWORN_BOND episode must remain ACTIVE",
                )
                // Lookup and Reply must agree on BOTH_ENDPOINTS_ACTIVE quarantine.
                val loader = WorldContextLoader(
                    env.db.familyEvidenceDao(), env.db.organizationEvidenceDao(), env.db.heroDirectoryDao(),
                    env.db.relationshipDao(), env.db.pendingCommandDao(), socialBondDao = env.db.socialBondDao(),
                    bondEvidenceDao = env.db.bondEvidenceDao(), heroIdentityDao = env.db.heroIdentityDao(),
                )
                val campaign = requireNotNull(env.db.campaignDao().findByKey(k.value))
                val replyWorld = loader.reply(campaign, GameDate(200, 6, 15).gameDay, null, 1L)
                val replyIdentities = requireNotNull(replyWorld.family).identities
                assertTrue(replyIdentities.isQuarantined(h.value))
                assertTrue(replyIdentities.isQuarantined(r.value))
                assertEquals(
                    ProposalFamilyDecision.DEFERRED_RELEVANT_DISPUTE,
                    ProposalEligibility.checkByIds(a, r, ProposalKind.CONFESS, false, replyWorld.family).decision,
                )
            }
        }
    }

    @Test
    fun reviewR2_staleAliasDefersDirectAndIntermediateRepairsThenReevaluatesOnPresent() = runBlocking {
        openEnv("f1-r2-stale").use { env ->
            val p = HeroId("WJ10001")
            val h = HeroId("WJ10112")
            val r = HeroId("WJ9")
            val a = HeroId("WJ10104")
            // Intermediate-node alias pair: X's father is H, Y's father is R -> siblings ONLY via H -> R.
            val x = HeroId("WJ20001")
            val y = HeroId("WJ20002")
            // Independent unaliased control pair: C and D are direct siblings.
            val c = HeroId("WJ10031")
            val d = HeroId("WJ10036")
            // Second consecutive PRESENT tick test pair: E claims H as father, F claims R as father.
            val e = HeroId("WJ20003")
            val f = HeroId("WJ20004")

            val day14 = GameDate(200, 6, 14)
            val k = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(p, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = day14,
                    playerHero = HeroRef(p, "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey

            fun buildTick(
                dayOffset: Int,
                identities: NativeHeroIdentitySnapshot?,
                includeSworn: Boolean,
                includeSecondPairSworn: Boolean = false,
            ) = DayTickEvent(
                date = GameDate(200, 6, 14 + dayOffset),
                heroes = listOf(
                    HeroSnapshot(p, "Cao Cao"),
                    HeroSnapshot(
                        a, "Cao Pi",
                        nativeSocial = NativeSocialSnapshot(
                            liveFamily = NativeFamilySnapshot(siblings = mapOf(h to SiblingRole.BROTHER)),
                            bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(
                                sworn = if (includeSworn) setOf(r) else emptySet(),
                            ),
                        ),
                    ),
                    HeroSnapshot(
                        r, "Cao Zhi",
                        nativeSocial = NativeSocialSnapshot(
                            bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(
                                sworn = if (includeSworn) setOf(a) else emptySet(),
                            ),
                        ),
                    ),
                    HeroSnapshot(
                        x, "ChildX",
                        nativeSocial = NativeSocialSnapshot(
                            liveFamily = NativeFamilySnapshot(fathers = setOf(h)),
                            bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(
                                sworn = if (includeSworn) setOf(y) else emptySet(),
                            ),
                        ),
                    ),
                    HeroSnapshot(
                        y, "ChildY",
                        nativeSocial = NativeSocialSnapshot(
                            liveFamily = NativeFamilySnapshot(fathers = setOf(r)),
                            bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(
                                sworn = if (includeSworn) setOf(x) else emptySet(),
                            ),
                        ),
                    ),
                    HeroSnapshot(
                        c, "Cao Hong",
                        nativeSocial = NativeSocialSnapshot(
                            liveFamily = NativeFamilySnapshot(siblings = mapOf(d to SiblingRole.BROTHER)),
                            bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(
                                sworn = if (includeSworn) setOf(d) else emptySet(),
                            ),
                        ),
                    ),
                    HeroSnapshot(
                        d, "Cao Ren",
                        nativeSocial = NativeSocialSnapshot(
                            bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(
                                sworn = if (includeSworn) setOf(c) else emptySet(),
                            ),
                        ),
                    ),
                    HeroSnapshot(
                        e, "ChildE",
                        nativeSocial = NativeSocialSnapshot(
                            liveFamily = NativeFamilySnapshot(fathers = setOf(h)),
                            bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(
                                sworn = if (includeSecondPairSworn) setOf(f) else emptySet(),
                            ),
                        ),
                    ),
                    HeroSnapshot(
                        f, "ChildF",
                        nativeSocial = NativeSocialSnapshot(
                            liveFamily = NativeFamilySnapshot(fathers = setOf(r)),
                            bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(
                                sworn = if (includeSecondPairSworn) setOf(e) else emptySet(),
                            ),
                        ),
                    ),
                ),
                referencedHeroNames = mapOf(h to "Cao Zhi"),
                deceasedHeroIds = setOf(h),
                heroIdentities = identities,
                repairSnapshotId = "f1-r2-snap",
            )

            // Tick 1 (day 14): PRESENT {H -> R}, no sworn bonds yet.
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(buildTick(0, NativeHeroIdentitySnapshot(mapOf(h to r)), includeSworn = false)),
                ),
            )
            // Tick 2 (day 15): UNAVAILABLE (null), sworn bonds appear on A<->R, X<->Y (intermediate alias), and C<->D (unaliased).
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(buildTick(1, null, includeSworn = true)),
                ),
            )

            // Read path STILL preserves H -> R in Lookup during UNAVAILABLE.
            val lookupRows = env.overview.journal(k.value, 1L, a).lookup!!.rows
            assertTrue(lookupRows.any { it.partner.heroId == r }, "Lookup must retain observed alias during UNAVAILABLE")
            assertTrue(lookupRows.none { it.partner.heroId == h }, "Historical ID must remain collapsed on read")

            val pairAR = io.github.hvtklab.heroai.contract.social.model.HeroPair.of(a, r)
            val pairXY = io.github.hvtklab.heroai.contract.social.model.HeroPair.of(x, y)
            val pairCD = io.github.hvtklab.heroai.contract.social.model.HeroPair.of(c, d)
            val pairEF = io.github.hvtklab.heroai.contract.social.model.HeroPair.of(e, f)

            suspend fun queuedRevokes() = env.db.pendingCommandDao().findUnacked(k.value)
                .map { decodeStoredCommand(it.payloadJson) }
                .filterIsInstance<io.github.hvtklab.heroai.contract.command.RevokeRelationCommand>()

            val revokesAfterUnavailable = queuedRevokes()
            assertTrue(revokesAfterUnavailable.none { it.pair == pairAR }, "Direct alias repair must defer on UNAVAILABLE")
            assertTrue(revokesAfterUnavailable.none { it.pair == pairXY }, "Intermediate-node alias repair must defer on UNAVAILABLE")
            assertEquals(1, revokesAfterUnavailable.count { it.pair == pairCD }, "Independent unaliased repair must NOT be blocked")

            // Tick 3 (day 16): PRESENT {H -> R} reconfirmed -> A<->R and X<->Y now queue once.
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 3L,
                    events = listOf(buildTick(2, NativeHeroIdentitySnapshot(mapOf(h to r)), includeSworn = true)),
                ),
            )
            val revokesAfterReconfirm = queuedRevokes()
            assertEquals(1, revokesAfterReconfirm.count { it.pair == pairAR }, "Direct alias repair must queue once after PRESENT")
            assertEquals(1, revokesAfterReconfirm.count { it.pair == pairXY }, "Intermediate alias repair must queue once after PRESENT")

            // Tick 4 (day 17): Second consecutive PRESENT tick (unchanged coverage row, observedDay < currentDay) -> still write-confirmed!
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 4L,
                    events = listOf(
                        buildTick(3, NativeHeroIdentitySnapshot(mapOf(h to r)), includeSworn = true, includeSecondPairSworn = true),
                    ),
                ),
            )
            val revokesAfterSecondPresent = queuedRevokes()
            assertEquals(1, revokesAfterSecondPresent.count { it.pair == pairEF }, "Two consecutive PRESENT ticks must remain write-confirmed")
            assertEquals(1, revokesAfterSecondPresent.count { it.pair == pairAR }, "Pending repair must not duplicate")
        }
    }

    @Test
    fun reviewR4_crushReadWriteConsistencyQuarantineHistoricalBondAndAliasDedup() = runBlocking {
        openEnv("f1-r4-crush").use { env ->
            val p = HeroId("WJ10001")
            val pHist = HeroId("WJ10001_OLD")
            // Quarantined pair: H and R both ACTIVE, P claims H as child.
            val h = HeroId("WJ10112")
            val r = HeroId("WJ9")
            // Valid unrelated confirmed alias: H2 -> R2.
            val h2 = HeroId("WJ10200")
            val r2 = HeroId("WJ20")
            // Confirmed alias with blocking SWORN_BOND recorded only on historical H3 -> R3.
            val h3 = HeroId("WJ10300")
            val r3 = HeroId("WJ30")

            val date = GameDate(200, 6, 14)
            val k = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(p, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = date,
                    playerHero = HeroRef(p, "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey

            val heroes = listOf(
                HeroSnapshot(
                    p, "Cao Cao",
                    nativeSocial = NativeSocialSnapshot(
                        liveFamily = NativeFamilySnapshot(children = setOf(h)),
                        bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(sworn = setOf(h3)),
                    ),
                ),
                HeroSnapshot(h, "Old"),
                HeroSnapshot(r, "New"),
                HeroSnapshot(r2, "Diao Chan"),
                HeroSnapshot(r3, "Sworn Runtime"),
            )
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = date,
                            heroes = heroes,
                            referencedHeroNames = mapOf(h2 to "Diao Chan", h3 to "Sworn Hist", pHist to "Cao Cao Hist"),
                            deceasedHeroIds = setOf(h2, h3, pHist),
                            heroIdentities = NativeHeroIdentitySnapshot(
                                mapOf(
                                    h to r,
                                    h2 to r2,
                                    h3 to r3,
                                    pHist to p,
                                ),
                            ),
                        ),
                    ),
                ),
            )

            // 1. Quarantined BOTH_ENDPOINTS_ACTIVE: journal and setCrush both reject marking crush; DB unchanged.
            val qJournal = env.overview.journal(k.value, 1L, r)
            assertFalse(qJournal.canMarkCrush, "Quarantined hero must not be markable in journal")
            assertNull(env.overview.setCrush(k.value, 1L, r, true), "Quarantined hero must be rejected by setCrush")
            assertTrue(env.db.playerCrushDao().findHeroIdsByCampaign(k.value).isEmpty())

            // Unmark under quarantine touches ONLY the exact requested ID.
            env.db.playerCrushDao().upsert(io.github.hvtklab.heroai.server.infra.database.entity.PlayerCrushEntity(k.value, h.value, 1L))
            env.db.playerCrushDao().upsert(io.github.hvtklab.heroai.server.infra.database.entity.PlayerCrushEntity(k.value, r.value, 2L))
            val unmarkH = env.overview.setCrush(k.value, 1L, h, false)
            assertNotNull(unmarkH)
            assertFalse(unmarkH.isCrush)
            assertEquals(listOf(r.value), env.db.playerCrushDao().findHeroIdsByCampaign(k.value))
            assertNotNull(env.overview.setCrush(k.value, 1L, r, false))
            assertTrue(env.db.playerCrushDao().findHeroIdsByCampaign(k.value).isEmpty())

            // 2. Confirmed alias pointing to player itself -> rejected in both journal and setCrush.
            assertFalse(env.overview.journal(k.value, 1L, pHist).canMarkCrush)
            assertNull(env.overview.setCrush(k.value, 1L, pHist, true))

            // 3. Blocking SWORN_BOND episode recorded ONLY on historical ID H3 -> R3 rejected in both journal and setCrush.
            val histBondPair = io.github.hvtklab.heroai.contract.social.model.HeroPair.of(p, h3)
            env.db.socialBondDao().insertAll(
                listOf(
                    io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity(
                        campaignKey = k.value,
                        heroAId = histBondPair.heroA.value,
                        heroBId = histBondPair.heroB.value,
                        bondType = io.github.hvtklab.heroai.contract.social.model.BondType.SWORN_BOND,
                        status = io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus.ACTIVE,
                        startedDay = date.gameDay,
                        source = io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource.NATIVE,
                    ),
                ),
            )
            assertFalse(env.overview.journal(k.value, 1L, r3).canMarkCrush)
            assertNull(env.overview.setCrush(k.value, 1L, r3, true))

            // 4. Valid unrelated confirmed alias H2 -> R2: allowed, deduplicated, canonicalized, and cleanly unmarked.
            assertTrue(env.overview.journal(k.value, 1L, r2).canMarkCrush)
            val marked = env.overview.setCrush(k.value, 1L, r2, true)
            assertNotNull(marked)
            assertEquals(r2, marked.heroId)
            assertTrue(marked.isCrush)
            assertEquals(listOf(r2), marked.crushHeroIds)
            // Repeated mark via historical ID must NOT create a second row.
            val repeated = env.overview.setCrush(k.value, 1L, h2, true)
            assertNotNull(repeated)
            assertEquals(1, env.db.playerCrushDao().findHeroIdsByCampaign(k.value).size)
            assertTrue(env.overview.journal(k.value, 1L, r2).isCrush)
            assertEquals(listOf(r2), env.overview.crushes(k.value, 1L).crushHeroIds)
            // Unmark removes all confirmed equivalent IDs cleanly.
            val unmarked = env.overview.setCrush(k.value, 1L, r2, false)
            assertNotNull(unmarked)
            assertFalse(unmarked.isCrush)
            assertTrue(env.db.playerCrushDao().findHeroIdsByCampaign(k.value).isEmpty())
            assertFalse(env.overview.journal(k.value, 1L, r2).isCrush)

            // 5. Legacy crush row stored on historical ID H2 is visible as R2 and removed when unmarking R2.
            env.db.playerCrushDao().upsert(io.github.hvtklab.heroai.server.infra.database.entity.PlayerCrushEntity(k.value, h2.value, 3L))
            assertTrue(env.overview.journal(k.value, 1L, r2).isCrush)
            assertEquals(listOf(r2), env.overview.crushes(k.value, 1L).crushHeroIds)
            assertNotNull(env.overview.setCrush(k.value, 1L, r2, false))
            assertTrue(env.db.playerCrushDao().findHeroIdsByCampaign(k.value).isEmpty())
        }
    }

    @Test
    fun reviewR3_missingRuntimeDoesNotInheritDeceasedAndTracksLifecycleAndRewind() = runBlocking {
        openEnv("f1-r3-absent").use { env ->
            val p = HeroId("WJ10001")
            val h = HeroId("WJ10112")
            val r = HeroId("WJ9")
            val trulyDead = HeroId("WJ10999")
            val day14 = GameDate(200, 6, 14)
            val day15 = GameDate(200, 6, 15)
            val day16 = GameDate(200, 6, 16)
            val k = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(p, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = day14,
                    playerHero = HeroRef(p, "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey

            val pHero = HeroSnapshot(
                p, "Cao Cao",
                nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = setOf(h, trulyDead))),
            )

            // Day 14: H is DECEASED with name "Cao Zhi", R is absent from roster/directory, trulyDead is unaliased DECEASED.
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = day14,
                            heroes = listOf(pHero),
                            referencedHeroNames = mapOf(h to "Cao Zhi", trulyDead to "Cao Ang"),
                            deceasedHeroIds = setOf(h, trulyDead),
                            heroIdentities = NativeHeroIdentitySnapshot(mapOf(h to r)),
                        ),
                    ),
                ),
            )
            // Internal merged directory keeps R as NOT_IN_PLAY (never inheriting DECEASED from H),
            // and D9-D15 Lookup API hides UNKNOWN/NOT_IN_PLAY rows while showing trulyDead (DECEASED).
            val loader = WorldContextLoader(
                env.db.familyEvidenceDao(), env.db.organizationEvidenceDao(), env.db.heroDirectoryDao(),
                env.db.relationshipDao(), socialBondDao = env.db.socialBondDao(),
                bondEvidenceDao = env.db.bondEvidenceDao(), heroIdentityDao = env.db.heroIdentityDao(),
            )
            val world14 = loader.lookup(k.value, day14.gameDay, p, mapOf(p.value to "Cao Cao"), "S10102", null, 1L)
            assertEquals(LookupPartnerStatus.NOT_IN_PLAY, world14.directory[r.value]?.status)
            assertEquals("Cao Zhi", world14.directory[r.value]?.name)
            val rows14 = env.overview.journal(k.value, 1L, p).lookup!!.rows
            assertEquals(1, rows14.size)
            assertTrue(rows14.none { it.partner.heroId == h }, "Historical ID must not appear as a separate row")
            assertTrue(rows14.none { it.partner.heroId == r }, "Absent runtime hero (NOT_IN_PLAY/UNKNOWN) must be hidden from Lookup (D9)")
            val rowDead14 = rows14.single { it.partner.heroId == trulyDead }
            assertEquals(LookupPartnerStatus.DECEASED, rowDead14.partnerStatus)
            // Must NOT fabricate any hero_directory row for R.
            assertTrue(env.db.heroDirectoryDao().findLatestAt(k.value, day14.gameDay).none { it.heroId == r.value })

            // Day 15: R enters live roster -> transitions NOT_IN_PLAY -> ACTIVE.
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = day15,
                            heroes = listOf(pHero, HeroSnapshot(r, "Cao Zhi")),
                            referencedHeroNames = mapOf(h to "Cao Zhi", trulyDead to "Cao Ang"),
                            deceasedHeroIds = setOf(h, trulyDead),
                            heroIdentities = NativeHeroIdentitySnapshot(mapOf(h to r)),
                        ),
                    ),
                ),
            )
            assertEquals(
                LookupPartnerStatus.ACTIVE,
                env.overview.journal(k.value, 1L, p).lookup!!.rows.single { it.partner.heroId == r }.partnerStatus,
            )

            // Day 16: R genuinely dies -> transitions ACTIVE -> DECEASED.
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 3L,
                    events = listOf(
                        DayTickEvent(
                            date = day16,
                            heroes = listOf(pHero),
                            referencedHeroNames = mapOf(h to "Cao Zhi", r to "Cao Zhi", trulyDead to "Cao Ang"),
                            deceasedHeroIds = setOf(h, r, trulyDead),
                            heroIdentities = NativeHeroIdentitySnapshot(mapOf(h to r)),
                        ),
                    ),
                ),
            )
            assertEquals(
                LookupPartnerStatus.DECEASED,
                env.overview.journal(k.value, 1L, p).lookup!!.rows.single { it.partner.heroId == r }.partnerStatus,
            )

            // Rewind to Day 14 (epoch 2) -> R returns to internal NOT_IN_PLAY and is hidden from Lookup again!
            env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(p, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = day14,
                    playerHero = HeroRef(p, "Cao Cao"),
                    sessionEpoch = 2L,
                ),
            )
            assertTrue(
                env.overview.journal(k.value, 2L, p).lookup!!.rows.none { it.partner.heroId == r },
                "After rewind to Day 14, absent runtime hero R must be hidden again",
            )
        }
    }

    @Test
    fun i11_i12_i17_supersededAckRollbackRetryControlRepairAndMaChaoCampaignSwitch() = runBlocking {
        // 1. I11 + I17: SUPERSEDED ACK closes pending command without closing ACTIVE bond episode;
        //    verified APPLIED ACK on control pair Cao Hong (WJ10031) <-> Cao Ren (WJ10036) closes episode cleanly.
        openEnv("f1-i11-i17").use { env ->
            val p = HeroId("WJ10001")
            val a = HeroId("WJ10104")
            val h = HeroId("WJ10112")
            val r = HeroId("WJ9")
            val caoHong = HeroId("WJ10031")
            val caoRen = HeroId("WJ10036")
            val day14 = GameDate(200, 6, 14)
            val k = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(p, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = day14,
                    playerHero = HeroRef(p, "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey

            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = day14,
                            heroes = listOf(
                                HeroSnapshot(p, "Cao Cao"),
                                HeroSnapshot(
                                    a, "Cao Pi",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(siblings = mapOf(h to SiblingRole.BROTHER)),
                                        bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(sworn = setOf(r)),
                                    ),
                                ),
                                HeroSnapshot(
                                    r, "Cao Zhi",
                                    nativeSocial = NativeSocialSnapshot(
                                        bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(sworn = setOf(a)),
                                    ),
                                ),
                                HeroSnapshot(
                                    caoHong, "Cao Hong",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(siblings = mapOf(caoRen to SiblingRole.BROTHER)),
                                        bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(sworn = setOf(caoRen)),
                                    ),
                                ),
                                HeroSnapshot(
                                    caoRen, "Cao Ren",
                                    nativeSocial = NativeSocialSnapshot(
                                        bonds = io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot(sworn = setOf(caoHong)),
                                    ),
                                ),
                            ),
                            referencedHeroNames = mapOf(h to "Cao Zhi"),
                            deceasedHeroIds = setOf(h),
                            heroIdentities = NativeHeroIdentitySnapshot(mapOf(h to r)),
                            repairSnapshotId = "sess:hash1",
                        ),
                    ),
                ),
            )

            val pairAR = io.github.hvtklab.heroai.contract.social.model.HeroPair.of(a, r)
            val pairControl = io.github.hvtklab.heroai.contract.social.model.HeroPair.of(caoHong, caoRen)
            val commands = CommandQueueService(
                env.db.pendingCommandDao(), env.tx, env.db.bridgeSessionDao(), env.db.campaignDao(),
                socialBonds = env.db.socialBondDao(), relationships = env.db.relationshipDao(),
            )
            val polled = commands.poll(k, sessionEpoch = 1L).commands
                .filterIsInstance<io.github.hvtklab.heroai.contract.command.RevokeRelationCommand>()
            val cmdAR = polled.single { it.pair == pairAR }
            val cmdControl = polled.single { it.pair == pairControl }

            // Bridge reports SUPERSEDED for A<->R (e.g., identity changed before write) and APPLIED for Cao Hong<->Cao Ren.
            val acked = commands.ack(
                io.github.hvtklab.heroai.contract.command.BridgeAckCommandsRequest(
                    campaignKey = k,
                    sessionEpoch = 1L,
                    commandIds = listOf(cmdAR.commandId, cmdControl.commandId),
                    appliedGameDay = day14.gameDay,
                    repairResults = listOf(
                        io.github.hvtklab.heroai.contract.command.BondRepairResult(
                            commandId = cmdAR.commandId,
                            pair = pairAR,
                            status = io.github.hvtklab.heroai.contract.command.BondRepairStatus.SUPERSEDED,
                            reason = "obsolete_capture",
                        ),
                        io.github.hvtklab.heroai.contract.command.BondRepairResult(
                            commandId = cmdControl.commandId,
                            pair = pairControl,
                            status = io.github.hvtklab.heroai.contract.command.BondRepairStatus.APPLIED,
                            restoredLevelAToB = cmdControl.restoredLevelAToB,
                            restoredLevelBToA = cmdControl.restoredLevelBToA,
                        ),
                    ),
                ),
            )
            assertEquals(2, acked)
            assertTrue(commands.poll(k, sessionEpoch = 1L).commands.isEmpty())
            // A<->R episode MUST remain ACTIVE because repair was SUPERSEDED.
            assertTrue(
                env.db.socialBondDao().findByPair(k.value, pairAR.heroA.value, pairAR.heroB.value)
                    .any { !it.isReverted && it.status == io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus.ACTIVE },
            )
            // Control pair Cao Hong <-> Cao Ren MUST be ENDED (REVOKED_KINSHIP).
            assertTrue(
                env.db.socialBondDao().findByPair(k.value, pairControl.heroA.value, pairControl.heroB.value)
                    .all { it.status == io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus.ENDED },
            )
        }

        // 2. I12: Rollback after alias insert leaves DB clean, retry succeeds once, and A -> B (Ma Chao WJ10015, WJ11049->WJ0) -> A has zero WJ0 leakage.
        openEnv("f1-i12-rollback-ab").use { env ->
            val caoCao = HeroId("WJ10001")
            val maChao = HeroId("WJ10015")
            val caoBiaoHist = HeroId("WJ10114")
            val maJiHist = HeroId("WJ11049")
            val wj0 = HeroId("WJ0")
            val day14 = GameDate(200, 6, 14)

            val kA = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(caoCao, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = day14,
                    playerHero = HeroRef(caoCao, "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey

            // Inject failure inside transaction after recordHeroIdentities -> must roll back completely!
            val failTick = DayTickEvent(
                date = day14,
                heroes = listOf(HeroSnapshot(caoCao, "Cao Cao"), HeroSnapshot(wj0, "Cao Biao")),
                heroIdentities = NativeHeroIdentitySnapshot(mapOf(caoBiaoHist to wj0)),
            )
            var threw = false
            try {
                env.tx.inTransaction {
                    env.db.heroIdentityDao().recordHeroIdentities(kA.value, failTick)
                    throw IllegalStateException("injected_pre_commit_failure")
                }
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue(threw)
            assertTrue(env.db.heroIdentityDao().findAliasesAt(kA.value, day14.gameDay).isEmpty())
            assertNull(env.db.heroIdentityDao().findLatestCoverageAt(kA.value, day14.gameDay))

            // Retry succeeds once (campaign A: WJ10114 -> WJ0 = Cao Biao).
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = kA, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = day14,
                            heroes = listOf(
                                HeroSnapshot(
                                    caoCao, "Cao Cao",
                                    nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = setOf(caoBiaoHist))),
                                ),
                                HeroSnapshot(wj0, "Cao Biao"),
                            ),
                            referencedHeroNames = mapOf(caoBiaoHist to "Cao Biao"),
                            deceasedHeroIds = setOf(caoBiaoHist),
                            heroIdentities = NativeHeroIdentitySnapshot(mapOf(caoBiaoHist to wj0)),
                        ),
                    ),
                ),
            )
            assertEquals(1, env.db.heroIdentityDao().findAliasesAt(kA.value, day14.gameDay).size)

            // Switch to campaign B (Ma Chao WJ10015, WJ11049 -> WJ0 = Ma Ji).
            val kB = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(maChao, ScenarioId("S10102"), "Ma Chao", 176),
                    currentDate = day14,
                    playerHero = HeroRef(maChao, "Ma Chao"),
                    sessionEpoch = 2L,
                ),
            ).campaignKey
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = kB, sessionEpoch = 2L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = day14,
                            heroes = listOf(
                                HeroSnapshot(
                                    maChao, "Ma Chao",
                                    nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(children = setOf(maJiHist))),
                                ),
                                HeroSnapshot(wj0, "Ma Ji"),
                            ),
                            referencedHeroNames = mapOf(maJiHist to "Ma Ji"),
                            deceasedHeroIds = setOf(maJiHist),
                            heroIdentities = NativeHeroIdentitySnapshot(mapOf(maJiHist to wj0)),
                        ),
                    ),
                ),
            )
            val rowB = env.overview.journal(kB.value, 2L, maChao).lookup!!.rows.single { it.partner.heroId == wj0 }
            assertEquals("Ma Ji", rowB.partner.name)

            // Switch back to campaign A (epoch 3) -> WJ0 is still Cao Biao, zero leakage from Ma Chao!
            env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(caoCao, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = day14,
                    playerHero = HeroRef(caoCao, "Cao Cao"),
                    sessionEpoch = 3L,
                ),
            )
            val rowA = env.overview.journal(kA.value, 3L, caoCao).lookup!!.rows.single { it.partner.heroId == wj0 }
            assertEquals("Cao Biao", rowA.partner.name)
            assertEquals(caoBiaoHist.value, env.db.heroIdentityDao().findAliasesAt(kA.value, day14.gameDay).single().historicalId)
        }
    }
}
