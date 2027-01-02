package io.github.hvtklab.heroai.server.service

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
import io.github.hvtklab.heroai.contract.session.ContractProtocol
import io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeClanSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeHeroIdentitySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeHouseholdSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.HeroAiDatabase
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.entity.PlayerCrushEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Covers Milestone 2 F2a (D16, D21–D25) Server pre-birth native Death suppression regressions:
 * L01, L02, L03, L05, L06, L07, L08, L10, L11, L12. (L04 is in Bridge Core; L09 is in Migration14To15Test.)
 */
class PreBirthDeathSuppressionTest {
    private class Env(val dir: File, val db: HeroAiDatabase) : AutoCloseable {
        val tx = RoomTransactionRunner(db)
        val proofs = ScenarioProofStore()
        val session = SessionService(
            db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
            bridgeSessionDao = db.bridgeSessionDao(),
            pendingChoiceDao = db.pendingChoiceDao(),
            socialBondDao = db.socialBondDao(),
            nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
            organizationEvidenceDao = db.organizationEvidenceDao(),
            heroDirectoryDao = db.heroDirectoryDao(),
            bondEvidenceDao = db.bondEvidenceDao(),
            heroIdentityDao = db.heroIdentityDao(),
        )
        val processor = GameEventProcessor(
            db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
            BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
            bridgeSessionDao = db.bridgeSessionDao(),
            pendingChoiceDao = db.pendingChoiceDao(),
            playerCrushDao = db.playerCrushDao(),
            socialBondDao = db.socialBondDao(),
            nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
            organizationEvidenceDao = db.organizationEvidenceDao(),
            heroDirectoryDao = db.heroDirectoryDao(),
            bondEvidenceDao = db.bondEvidenceDao(),
            heroIdentityDao = db.heroIdentityDao(),
        )
        val overview = SocialOverviewService.fromDatabase(db, session, tx, proofs)
        override fun close() {
            db.close()
            dir.deleteRecursively()
        }
    }

    private fun openEnv(prefix: String): Env {
        val dir = Files.createTempDirectory(prefix).toFile()
        return Env(dir, openHeroAiDatabase(File(dir, "memory.db").absolutePath))
    }

    @Test
    fun l01_l02_l03_guanduCaoCaoAndMaChaoSuppressPreBirthDeathsWhileKeepingTrueDeceasedAndActiveChildren() = runBlocking {
        openEnv("f2a-l01-l03").use { env ->
            val date = GameDate(200, 6, 14)
            val caoCao = HeroId("WJ10001")
            val caoPi = HeroId("WJ10104")
            val caoKai = HeroId("WJ1005215") // born 205
            val caoFang = HeroId("WJ1000115") // born 232
            val caoHuan = HeroId("WJ1014415") // born 246
            val caoAng = HeroId("WJ10136") // born 175, true Death
            val caoSong = HeroId("WJ10819") // born 132, true Death
            val caoChongRt = HeroId("WJ7")
            val caoChongHist = HeroId("WJ1014515")
            val caoZhiRt = HeroId("WJ9")
            val caoZhiHist = HeroId("WJ10112")
            val sunQuan = HeroId("WJ10020")
            val sunHe = HeroId("WJ10482")

            val kCao = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(caoCao, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = date,
                    playerHero = HeroRef(caoCao, "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey

            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = kCao, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = date,
                            heroes = listOf(
                                HeroSnapshot(
                                    caoCao, "Cao Cao",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(
                                            fathers = setOf(caoSong),
                                            children = setOf(caoPi, caoAng, caoChongHist, caoZhiHist, caoKai),
                                        ),
                                    ),
                                ),
                                HeroSnapshot(
                                    caoPi, "Cao Pi",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(
                                            fathers = setOf(caoCao),
                                            children = setOf(caoKai, caoHuan),
                                        ),
                                    ),
                                ),
                                HeroSnapshot(caoChongRt, "Cao Chong", age = 4),
                                HeroSnapshot(
                                    caoZhiRt, "Cao Zhi",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(fathers = setOf(caoCao)),
                                    ),
                                ),
                                HeroSnapshot(
                                    sunQuan, "Sun Quan",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(children = setOf(sunHe)),
                                    ),
                                ),
                            ),
                            referencedHeroNames = mapOf(
                                caoKai to "Cao Kai",
                                caoFang to "Cao Fang",
                                caoHuan to "Cao Huan",
                                caoAng to "Cao Ang",
                                caoSong to "Cao Song",
                                caoChongHist to "Cao Chong",
                                caoZhiHist to "Cao Zhi",
                                sunHe to "Sun He",
                            ),
                            deceasedHeroIds = setOf(caoAng, caoSong, caoChongHist, caoZhiHist),
                            preBirthDeathHeroIds = setOf(caoKai, caoFang, caoHuan),
                            heroIdentities = NativeHeroIdentitySnapshot(
                                mapOf(caoChongHist to caoChongRt, caoZhiHist to caoZhiRt),
                            ),
                        ),
                    ),
                ),
            )

            // L01: Cao Pi hides Cao Kai and Cao Huan; Cao Fang direct lookup empty; directory has preBirthDeath = true.
            val caoPiRows = env.overview.journal(kCao.value, 1L, caoPi).lookup!!.rows
            assertTrue(caoPiRows.none { it.partner.heroId in setOf(caoKai, caoFang, caoHuan) })
            assertTrue(env.overview.journal(kCao.value, 1L, caoFang).lookup!!.rows.isEmpty())
            val dirCao = env.db.heroDirectoryDao().findLatestAt(kCao.value, date.gameDay).associateBy { it.heroId }
            assertTrue(dirCao[caoKai.value]!!.preBirthDeath)
            assertEquals(LookupPartnerStatus.NOT_IN_PLAY, dirCao[caoKai.value]!!.status)
            assertTrue(dirCao[caoFang.value]!!.preBirthDeath)
            assertTrue(dirCao[caoHuan.value]!!.preBirthDeath)

            // L03: Cao Ang & Cao Song true DECEASED (†); Cao Chong WJ7 ACTIVE; Cao Zhi WJ9 once ACTIVE; Sun He hidden.
            val caoCaoRows = env.overview.journal(kCao.value, 1L, caoCao).lookup!!.rows
            assertEquals(LookupPartnerStatus.DECEASED, caoCaoRows.single { it.partner.heroId == caoAng }.partnerStatus)
            assertEquals(LookupPartnerStatus.DECEASED, caoCaoRows.single { it.partner.heroId == caoSong }.partnerStatus)
            assertEquals(LookupPartnerStatus.ACTIVE, caoCaoRows.single { it.partner.heroId == caoChongRt }.partnerStatus)
            assertEquals(LookupPartnerStatus.ACTIVE, caoCaoRows.single { it.partner.heroId == caoZhiRt }.partnerStatus)
            assertTrue(caoCaoRows.none { it.partner.heroId == caoZhiHist })
            assertTrue(env.overview.journal(kCao.value, 1L, sunQuan).lookup!!.rows.none { it.partner.heroId == sunHe })

            // L02: Ma Chao campaign in year 200 suppresses Ma Cheng & Cao Fang independently of player Cao Cao.
            val maChao = HeroId("WJ10015")
            val maCheng = HeroId("WJ1013115") // born 214
            val kMa = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(maChao, ScenarioId("S10102"), "Ma Chao", 176),
                    currentDate = date,
                    playerHero = HeroRef(maChao, "Ma Chao"),
                    sessionEpoch = 2L,
                ),
            ).campaignKey
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = kMa, sessionEpoch = 2L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = date,
                            heroes = listOf(
                                HeroSnapshot(
                                    maChao, "Ma Chao",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(children = setOf(maCheng)),
                                    ),
                                ),
                            ),
                            referencedHeroNames = mapOf(maCheng to "Ma Cheng", caoFang to "Cao Fang"),
                            deceasedHeroIds = emptySet(),
                            preBirthDeathHeroIds = setOf(maCheng, caoFang),
                        ),
                    ),
                ),
            )
            assertTrue(env.overview.journal(kMa.value, 2L, maChao).lookup!!.rows.none { it.partner.heroId in setOf(maCheng, caoFang) })
        }
    }

    @Test
    fun legacyOverlapKeepsActiveBondAndEndsOnlyTheDeceasedPartnersBond() = runBlocking {
        openEnv("legacy-death-overlap").use { env ->
            val player = HeroId("WJ10001")
            val active = HeroId("WJ1005215")
            val deceased = HeroId("WJ10136")
            val date = GameDate(205, 6, 14)
            val key = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = date, playerHero = HeroRef(player, "Cao Cao"), sessionEpoch = 1L,
                ),
            ).campaignKey
            for (partner in listOf(active, deceased)) {
                env.db.socialBondDao().insert(
                    SocialBondEntity(
                        campaignKey = key.value, heroAId = player.value, heroBId = partner.value,
                        bondType = BondType.SWORN_BOND, startedDay = date.gameDay,
                    ),
                )
            }
            val tick = DayTickEvent(
                date = date,
                heroes = listOf(HeroSnapshot(player, "Cao Cao"), HeroSnapshot(active, "Cao Kai")),
                deceasedHeroIds = setOf(active, deceased),
            )
            env.processor.process(
                BridgeSendEventsRequest(campaignKey = key, sessionEpoch = 1L, batchSequence = 1L, events = listOf(tick)),
            )
            val directory = env.db.heroDirectoryDao().findLatestAt(key.value, date.gameDay).associateBy { it.heroId }
            val episodes = env.db.socialBondDao().findAllByCampaign(key.value)
            assertEquals(LookupPartnerStatus.ACTIVE, directory.getValue(active.value).status)
            assertEquals(SocialBondStatus.ACTIVE, episodes.single { it.heroBId == active.value }.status)
            assertEquals(SocialBondEndReason.PARTNER_DIED, episodes.single { it.heroBId == deceased.value }.endReason)
        }
    }

    @Test
    fun l05_l06_l11_persistsPastBirthYearSuppressesFalsePartnerDiedAndClearsOnlyOnGenuineActive() = runBlocking {
        openEnv("f2a-l05-l06-l11").use { env ->
            val caoCao = HeroId("WJ10001")
            val caoKai = HeroId("WJ1005215") // born 205
            val trueDead = HeroId("WJ10136")
            val d200 = GameDate(200, 6, 14)
            val d205 = GameDate(205, 6, 14)
            val d206 = GameDate(206, 6, 14)
            val d207 = GameDate(207, 6, 14)
            val d208 = GameDate(208, 6, 14)

            val k = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(caoCao, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = d200,
                    playerHero = HeroRef(caoCao, "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey

            // Seed an active SWORN_BOND between caoCao and caoKai to test L11 (must NOT end with PARTNER_DIED on suppressed death).
            env.db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = k.value,
                    heroAId = caoCao.value,
                    heroBId = caoKai.value,
                    bondType = BondType.SWORN_BOND,
                    status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.NATIVE,
                    startedDay = d200.gameDay,
                ),
            )
            // Control bond with trueDead that MUST end with PARTNER_DIED on real death.
            env.db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = k.value,
                    heroAId = caoCao.value,
                    heroBId = trueDead.value,
                    bondType = BondType.SWORN_BOND,
                    status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.NATIVE,
                    startedDay = d200.gameDay,
                ),
            )

            // Year 200: caoKai reported in preBirthDeathHeroIds, trueDead in deceasedHeroIds.
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = d200,
                            heroes = listOf(HeroSnapshot(caoCao, "Cao Cao")),
                            referencedHeroNames = mapOf(caoKai to "Cao Kai", trueDead to "Cao Ang"),
                            deceasedHeroIds = setOf(trueDead),
                            preBirthDeathHeroIds = setOf(caoKai),
                        ),
                    ),
                ),
            )

            val bondsAfter200 = env.db.socialBondDao().findAllByCampaign(k.value).associateBy { it.heroBId }
            assertEquals(SocialBondStatus.ACTIVE, bondsAfter200[caoKai.value]!!.status, "Suppressed pre-birth death must not end bond")
            assertEquals(SocialBondEndReason.PARTNER_DIED, bondsAfter200[trueDead.value]!!.endReason, "Control real death must end bond")

            // L05: Year 205 and 206 (past birthYear 205), raw Death arrives in deceasedHeroIds -> STILL suppressed!
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = d205,
                            heroes = listOf(HeroSnapshot(caoCao, "Cao Cao")),
                            deceasedHeroIds = setOf(caoKai, trueDead),
                            preBirthDeathHeroIds = emptySet(),
                        ),
                    ),
                ),
            )
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 3L,
                    events = listOf(
                        DayTickEvent(
                            date = d206,
                            heroes = listOf(HeroSnapshot(caoCao, "Cao Cao")),
                            deceasedHeroIds = setOf(caoKai, trueDead),
                            preBirthDeathHeroIds = emptySet(),
                        ),
                    ),
                ),
            )
            val dir206 = env.db.heroDirectoryDao().findLatestAt(k.value, d206.gameDay).single { it.heroId == caoKai.value }
            assertEquals(LookupPartnerStatus.NOT_IN_PLAY, dir206.status)
            assertTrue(dir206.preBirthDeath)
            assertEquals(d200.gameDay, dir206.observedDay, "Unchanged suppressed ticks must not append duplicate rows")
            assertEquals(
                SocialBondStatus.ACTIVE,
                env.db.socialBondDao().findAllByCampaign(k.value).single { it.heroBId == caoKai.value }.status,
            )

            // L06: Year 207 — caoKai genuinely appears ACTIVE -> clears flag.
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 4L,
                    events = listOf(
                        DayTickEvent(
                            date = d207,
                            heroes = listOf(HeroSnapshot(caoCao, "Cao Cao"), HeroSnapshot(caoKai, "Cao Kai")),
                            deceasedHeroIds = setOf(caoKai, trueDead), // stale death on the first active tick
                            preBirthDeathHeroIds = emptySet(),
                        ),
                    ),
                ),
            )
            val dir207 = env.db.heroDirectoryDao().findLatestAt(k.value, d207.gameDay).single { it.heroId == caoKai.value }
            assertEquals(LookupPartnerStatus.ACTIVE, dir207.status)
            assertFalse(dir207.preBirthDeath)
            val bond207 = env.db.socialBondDao().findAllByCampaign(k.value).single { it.heroBId == caoKai.value }
            assertEquals(SocialBondStatus.ACTIVE, bond207.status)

            // Year 208 — real death after active -> now DECEASED (†) and PARTNER_DIED runs once.
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 5L,
                    events = listOf(
                        DayTickEvent(
                            date = d208,
                            heroes = listOf(HeroSnapshot(caoCao, "Cao Cao")),
                            deceasedHeroIds = setOf(caoKai, trueDead),
                            preBirthDeathHeroIds = emptySet(),
                        ),
                    ),
                ),
            )
            val dir208 = env.db.heroDirectoryDao().findLatestAt(k.value, d208.gameDay).single { it.heroId == caoKai.value }
            assertEquals(LookupPartnerStatus.DECEASED, dir208.status)
            assertFalse(dir208.preBirthDeath)
            val bondAfter208 = env.db.socialBondDao().findAllByCampaign(k.value).single { it.heroBId == caoKai.value }
            assertEquals(SocialBondEndReason.PARTNER_DIED, bondAfter208.endReason)
        }
    }

    @Test
    fun l07_l08_l10_l12_coverageLossRewindCampaignIsolationSurfacesAndNonBlacklist() = runBlocking {
        openEnv("f2a-l07-l12").use { env ->
            val playerA = HeroId("WJ10001")
            val playerB = HeroId("WJ10015")
            val sharedWj0 = HeroId("WJ0")
            val caoKai = HeroId("WJ1005215")
            val normalChild = HeroId("WJ20099")
            val d1 = GameDate(200, 6, 14)
            val d2 = GameDate(200, 6, 15)
            val d3 = GameDate(200, 6, 16)

            val kA = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(playerA, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = d1,
                    playerHero = HeroRef(playerA, "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey

            // Day 1: playerA + normalChild (L12: player child without pre-birth death stays ACTIVE!).
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = kA, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = d1,
                            heroes = listOf(HeroSnapshot(playerA, "Cao Cao"), HeroSnapshot(normalChild, "Normal Child")),
                            deceasedHeroIds = emptySet(),
                            preBirthDeathHeroIds = emptySet(),
                        ),
                    ),
                ),
            )
            // Day 2: caoKai and sharedWj0 marked pre-birth death; also give caoKai score, clan, household, legacy crush (L10).
            env.db.relationshipDao().upsert(
                RelationshipEntity(
                    campaignKey = kA.value,
                    heroAId = playerA.value,
                    heroBId = caoKai.value,
                    gameDay = d2.gameDay,
                    favor = 300,
                    respect = 100,
                    gratitude = 0,
                    approval = 0,
                    battleCompat = 0,
                    socialCompat = 0,
                    lastInteractionDay = d2.gameDay,
                    cooldownUntilMonthIndex = 0,
                    isReverted = false,
                ),
            )
            env.db.playerCrushDao().upsert(PlayerCrushEntity(kA.value, caoKai.value, d2.gameDay.toLong()))

            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = kA, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = d2,
                            heroes = listOf(
                                HeroSnapshot(
                                    playerA, "Cao Cao",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(children = setOf(caoKai, normalChild)),
                                        bonds = NativeBondSnapshot(sworn = setOf(caoKai)),
                                    ),
                                ),
                                HeroSnapshot(normalChild, "Normal Child"),
                            ),
                            liveClans = mapOf(ClanId("C1") to NativeClanSnapshot(playerA, setOf(playerA, caoKai))),
                            playerHousehold = NativeHouseholdSnapshot(playerA, setOf(caoKai)),
                            deceasedHeroIds = emptySet(),
                            preBirthDeathHeroIds = setOf(caoKai, sharedWj0),
                        ),
                    ),
                ),
            )

            // L07: Unavailable coverage (null) + missing names must NOT clear flag.
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = kA, sessionEpoch = 1L, batchSequence = 3L,
                    events = listOf(
                        DayTickEvent(
                            date = d3,
                            heroes = listOf(HeroSnapshot(playerA, "Cao Cao"), HeroSnapshot(normalChild, "Normal Child")),
                            deceasedHeroIds = null,
                            preBirthDeathHeroIds = null,
                        ),
                    ),
                ),
            )
            val dirD3 = env.db.heroDirectoryDao().findLatestAt(kA.value, d3.gameDay).associateBy { it.heroId }
            assertTrue(dirD3[caoKai.value]!!.preBirthDeath)
            assertEquals(LookupPartnerStatus.ACTIVE, dirD3[normalChild.value]!!.status)

            // L10: Suppressed caoKai hidden from Lookup, Dashboard, Crush list; cannot mark new crush, can unmark legacy.
            val lookupA = env.overview.journal(kA.value, 1L, playerA).lookup!!
            assertTrue(lookupA.rows.none { it.partner.heroId == caoKai })
            assertTrue(lookupA.rows.any { it.partner.heroId == normalChild })
            assertTrue(env.overview.overview().relationships.none { it.heroA.heroId == caoKai || it.heroB.heroId == caoKai })
            assertTrue(caoKai !in env.overview.crushes(kA.value, 1L).crushHeroIds)
            assertNull(env.overview.setCrush(kA.value, 1L, caoKai, true))
            val unmarked = env.overview.setCrush(kA.value, 1L, caoKai, false)!!
            assertFalse(unmarked.isCrush)

            // L08: Campaign B with same WJ0 ID is completely independent.
            val kB = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(playerB, ScenarioId("S10102"), "Ma Chao", 176),
                    currentDate = d2,
                    playerHero = HeroRef(playerB, "Ma Chao"),
                    sessionEpoch = 2L,
                ),
            ).campaignKey
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = kB, sessionEpoch = 2L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = d2,
                            heroes = listOf(HeroSnapshot(playerB, "Ma Chao"), HeroSnapshot(sharedWj0, "Ma Runtime")),
                            deceasedHeroIds = emptySet(),
                            preBirthDeathHeroIds = emptySet(),
                        ),
                    ),
                ),
            )
            assertEquals(
                LookupPartnerStatus.ACTIVE,
                env.db.heroDirectoryDao().findLatestAt(kB.value, d2.gameDay).single { it.heroId == sharedWj0.value }.status,
            )

            // L08: Rewind campaign A back to day 1 (before flag) -> reverts day 2 pre-birth flag.
            env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(playerA, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = d1,
                    playerHero = HeroRef(playerA, "Cao Cao"),
                    sessionEpoch = 3L,
                ),
            )
            assertTrue(env.db.heroDirectoryDao().findLatestAt(kA.value, d1.gameDay).none { it.heroId == caoKai.value })
        }
    }
}
