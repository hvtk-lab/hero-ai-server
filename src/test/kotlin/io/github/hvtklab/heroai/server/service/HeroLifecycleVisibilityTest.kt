package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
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
import io.github.hvtklab.heroai.contract.social.lookup.LookupFactCode
import io.github.hvtklab.heroai.contract.social.lookup.LookupFilter
import io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeClanSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeHeroIdentitySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeHouseholdSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.ProposalEligibility
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.ProposalFamilyDecision
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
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
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Covers Milestone 2 Hero Lifecycle visibility and graph-preservation rules (D9–D15, L01–L09).
 */
class HeroLifecycleVisibilityTest {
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
    fun l01_l02_l03_sunQuanHidesUnbornDescendantsWhileCaoChongAndDeceasedRemainVisible() = runBlocking {
        openEnv("lifecycle-l01-l03").use { env ->
            val caoCao = HeroId("WJ10001")
            val sunQuan = HeroId("WJ10020")
            val sunHe = HeroId("WJ10482")
            val sunHao = HeroId("WJ10250")
            val sunLiang = HeroId("WJ10494")
            val caoChongRuntime = HeroId("WJ7")
            val caoChongHist = HeroId("WJ1014515")
            val caoAngDead = HeroId("WJ10105")
            val date = GameDate(200, 6, 14)

            val k = env.session.syncSession(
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
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = date,
                            heroes = listOf(
                                HeroSnapshot(
                                    caoCao, "Cao Cao",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(children = setOf(caoChongHist, caoAngDead)),
                                    ),
                                ),
                                HeroSnapshot(caoChongRuntime, "Cao Chong", age = 4),
                                HeroSnapshot(
                                    sunQuan, "Sun Quan",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(children = setOf(sunHe, sunLiang)),
                                    ),
                                ),
                            ),
                            referencedHeroNames = mapOf(
                                sunHe to "Sun He",
                                sunHao to "Sun Hao",
                                sunLiang to "Sun Liang",
                                caoChongHist to "Cao Chong",
                                caoAngDead to "Cao Ang",
                            ),
                            deceasedHeroIds = setOf(caoChongHist, caoAngDead),
                            heroIdentities = NativeHeroIdentitySnapshot(mapOf(caoChongHist to caoChongRuntime)),
                        ),
                    ),
                ),
            )

            // L01: Opening Sun Quan hides unborn Sun He, Sun Hao, Sun Liang from rows and direct Lookup.
            val sunQuanLookup = env.overview.journal(k.value, 1L, sunQuan).lookup!!
            val sunQuanPartnerIds = sunQuanLookup.rows.map { it.partner.heroId }
            assertTrue(sunHe !in sunQuanPartnerIds)
            assertTrue(sunHao !in sunQuanPartnerIds)
            assertTrue(sunLiang !in sunQuanPartnerIds)
            assertTrue(sunQuanLookup.rows.none { it.partnerStatus == LookupPartnerStatus.NOT_IN_PLAY })

            val directUnborn = env.overview.journal(k.value, 1L, sunHao)
            assertTrue(directUnborn.lookup!!.rows.isEmpty())
            assertFalse(directUnborn.canMarkCrush)

            // L02: Present child Cao Chong (WJ7, aliased from DECEASED WJ1014515) appears once as ACTIVE, no †.
            val caoCaoRows = env.overview.journal(k.value, 1L, caoCao).lookup!!.rows
            assertTrue(caoCaoRows.none { it.partner.heroId == caoChongHist })
            val caoChongRow = caoCaoRows.single { it.partner.heroId == caoChongRuntime }
            assertEquals(LookupPartnerStatus.ACTIVE, caoChongRow.partnerStatus)
            assertTrue(LookupFilter.FAMILY in caoChongRow.filters)

            // L03: Truly deceased Cao Ang appears once as DECEASED (†).
            val caoAngRow = caoCaoRows.single { it.partner.heroId == caoAngDead }
            assertEquals(LookupPartnerStatus.DECEASED, caoAngRow.partnerStatus)
        }
    }

    @Test
    fun l05_l06_l07_l08_l09_hiddenNodesStayInGraphProtectSharedChildrenAndNeverLeakViaOtherSources() = runBlocking {
        openEnv("lifecycle-l05-l09").use { env ->
            val player = HeroId("WJ10001")
            val heroA = HeroId("WJ20001")
            val heroB = HeroId("WJ20002")
            val hiddenFather = HeroId("WJ29001")
            val hiddenSharedChild = HeroId("WJ29002")
            val hiddenUnborn = HeroId("WJ29003")
            val confirmedDead = HeroId("WJ29004")
            val day14 = GameDate(200, 6, 14)
            val day15 = GameDate(200, 6, 15)

            val k = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = day14,
                    playerHero = HeroRef(player, "Cao Cao"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey

            // Day 14: heroA and heroB share hiddenFather (UNKNOWN/NOT_IN_PLAY), AND share hiddenSharedChild,
            // AND have an active LOVER bond (must be protected by hiddenSharedChild!).
            // hiddenUnborn has live clan, household, score, and bond — must STILL not leak into Lookup!
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = day14,
                            heroes = listOf(
                                HeroSnapshot(
                                    player, "Cao Cao",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(children = setOf(confirmedDead)),
                                    ),
                                ),
                                HeroSnapshot(
                                    heroA, "Hero A",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(
                                            fathers = setOf(hiddenFather),
                                            children = setOf(hiddenSharedChild),
                                        ),
                                        bonds = NativeBondSnapshot(romance = mapOf(heroB to BondType.LOVER)),
                                    ),
                                ),
                                HeroSnapshot(
                                    heroB, "Hero B",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(
                                            fathers = setOf(hiddenFather),
                                            children = setOf(hiddenSharedChild),
                                        ),
                                        bonds = NativeBondSnapshot(romance = mapOf(heroA to BondType.LOVER)),
                                    ),
                                ),
                            ),
                            referencedHeroNames = mapOf(
                                hiddenFather to "Hidden Ancestor",
                                hiddenSharedChild to "Hidden Child",
                                hiddenUnborn to "Future Officer",
                                confirmedDead to "Confirmed Dead",
                            ),
                            deceasedHeroIds = setOf(confirmedDead),
                            liveClans = mapOf(ClanId("CLAN_1") to NativeClanSnapshot(headHeroId = player, memberHeroIds = setOf(player, hiddenUnborn))),
                            playerHousehold = NativeHouseholdSnapshot(principalHeroId = player, retainerHeroIds = setOf(hiddenUnborn)),
                            repairSnapshotId = "sess:empty",
                        ),
                    ),
                ),
            )
            // Also seed direct score and bond for hiddenUnborn (L09).
            val pairUnborn = HeroPair.of(player, hiddenUnborn)
            env.db.relationshipDao().upsert(
                RelationshipEntity(
                    campaignKey = k.value,
                    heroAId = pairUnborn.heroA.value,
                    heroBId = pairUnborn.heroB.value,
                    gameDay = day14.gameDay,
                    favor = 800,
                    favorBToA = 800,
                ),
            )
            env.db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = k.value,
                    heroAId = pairUnborn.heroA.value,
                    heroBId = pairUnborn.heroB.value,
                    bondType = BondType.SWORN_BOND,
                    startedDay = day14.gameDay,
                ),
            )

            // L09: hiddenUnborn NEVER leaks via score, bond, clan, or household!
            val playerRows14 = env.overview.journal(k.value, 1L, player).lookup!!.rows
            assertTrue(playerRows14.none { it.partner.heroId == hiddenUnborn })
            assertTrue(playerRows14.none { it.partnerStatus == LookupPartnerStatus.NOT_IN_PLAY })

            // L06: heroA sees heroB as SIBLING via hiddenFather, while hiddenFather itself is hidden from Lookup!
            val heroARows14 = env.overview.journal(k.value, 1L, heroA).lookup!!.rows
            assertTrue(heroARows14.none { it.partner.heroId == hiddenFather })
            assertTrue(heroARows14.none { it.partner.heroId == hiddenSharedChild })
            val rowAB = heroARows14.single { it.partner.heroId == heroB }
            assertTrue(rowAB.facts.any { it.code == LookupFactCode.SIBLING })

            // L06: Proposal eligibility still blocks heroA <-> heroB via hiddenFather.
            val loader = WorldContextLoader(
                env.db.familyEvidenceDao(), env.db.organizationEvidenceDao(), env.db.heroDirectoryDao(),
                env.db.relationshipDao(), socialBondDao = env.db.socialBondDao(),
                bondEvidenceDao = env.db.bondEvidenceDao(), heroIdentityDao = env.db.heroIdentityDao(),
            )
            val prepared = requireNotNull(loader.evidence(k.value, day14.gameDay, "S10102", null, activeHeroIds = setOf(player.value, heroA.value, heroB.value)).family)
            assertEquals(
                ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP,
                ProposalEligibility.checkByIds(heroA, heroB, ProposalKind.MARRY, false, prepared).decision,
            )

            // L07: Shared-child protection via hiddenSharedChild prevented revoking LOVER bond between heroA & heroB!
            val revokes = env.db.pendingCommandDao().findUnacked(k.value)
                .map { decodeStoredCommand(it.payloadJson) }
                .filterIsInstance<RevokeRelationCommand>()
                .filter { it.pair == HeroPair.of(heroA, heroB) }
            assertTrue(revokes.isEmpty(), "Hidden shared child must still protect romantic bond from revocation")

            // L05 + L08: Day 15 — hiddenUnborn enters live roster (appears once as ACTIVE),
            // and deceasedHeroIds is null (unavailable) -> confirmedDead remains DECEASED!
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = day15,
                            heroes = listOf(
                                HeroSnapshot(
                                    player, "Cao Cao",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(children = setOf(confirmedDead)),
                                    ),
                                ),
                                HeroSnapshot(hiddenUnborn, "Future Officer"),
                            ),
                            referencedHeroNames = mapOf(confirmedDead to "Confirmed Dead"),
                            deceasedHeroIds = null, // L08: unavailable
                        ),
                    ),
                ),
            )
            val playerRows15 = env.overview.journal(k.value, 1L, player).lookup!!.rows
            assertEquals(LookupPartnerStatus.ACTIVE, playerRows15.single { it.partner.heroId == hiddenUnborn }.partnerStatus)
            assertEquals(LookupPartnerStatus.DECEASED, playerRows15.single { it.partner.heroId == confirmedDead }.partnerStatus)

            // L05: Rewind to Day 14 (epoch 2) -> hiddenUnborn is hidden again (no future leak).
            env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = day14,
                    playerHero = HeroRef(player, "Cao Cao"),
                    sessionEpoch = 2L,
                ),
            )
            val playerRowsRewound = env.overview.journal(k.value, 2L, player).lookup!!.rows
            assertTrue(playerRowsRewound.none { it.partner.heroId == hiddenUnborn })
        }
    }

    private suspend fun Env.lifecycleCase(
        preTick: Boolean = false,
        run: suspend (String, HeroId) -> Unit,
    ) {
        val p = HeroId("WJ10001")
        val date = GameDate(200, 6, 14)
        val key = session.syncSession(
            BridgeSyncSessionRequest(
                schemaVersion = ContractProtocol.VERSION,
                campaign = CampaignRef(p, ScenarioId("S10102"), "Cao Cao", 155),
                currentDate = date, playerHero = HeroRef(p, "Cao Cao"), sessionEpoch = 1L,
            ),
        ).campaignKey
        if (!preTick) {
            processor.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = date,
                            heroes = listOf(HeroSnapshot(p, "Cao Cao"), HeroSnapshot(HeroId("WJ10020"), "Sun Quan")),
                            referencedHeroNames = mapOf(
                                HeroId("WJ10250") to "Sun Hao", HeroId("WJ10494") to "Sun Liang",
                                HeroId("WJ29003") to "Future Officer",
                            ),
                            deceasedHeroIds = emptySet(),
                        ),
                    ),
                ),
            )
        }
        run(key.value, p)
    }

    @Test
    fun lr1_hiddenTargetsCannotBeMarked() = runBlocking {
        openEnv("lr1").use { env ->
            env.lifecycleCase { key, _ ->
                val ids = listOf("WJ10250", "WJ10494", "WJ999999").map(::HeroId)
                val before = env.db.playerCrushDao().findHeroIdsByCampaign(key).toSet()
                val accepted = ids.filter { id ->
                    assertFalse(env.overview.journal(key, 1L, id).canMarkCrush)
                    env.overview.setCrush(key, 1L, id, true) != null
                }
                assertTrue(accepted.isEmpty(), "Accepted hidden IDs: $accepted")
                assertEquals(before, env.db.playerCrushDao().findHeroIdsByCampaign(key).toSet())
                for (id in ids) {
                    val after = env.overview.journal(key, 1L, id)
                    assertFalse(after.isCrush)
                    assertFalse(id in after.crushHeroIds)
                }
            }
        }
    }

    @Test
    fun lr3_preTickLegacyScoreDoesNotRevealUnknown() = runBlocking {
        openEnv("lr3").use { env ->
            env.lifecycleCase(preTick = true) { key, p ->
                val h = HeroId("WJ10250")
                env.db.relationshipDao().upsert(
                    RelationshipEntity(
                        campaignKey = key, heroAId = p.value, heroBId = h.value,
                        gameDay = GameDate(200, 6, 14).gameDay, favor = 800, favorBToA = 800,
                    ),
                )
                val rows = env.overview.journal(key, 1L, p).lookup!!.rows
                assertTrue(rows.isEmpty(), "Before first tick: $rows")
                val direct = env.overview.journal(key, 1L, h)
                assertTrue(direct.lookup!!.rows.isEmpty())
                assertFalse(direct.canMarkCrush)
                assertEquals(1, env.db.relationshipDao().findActiveByCampaign(key).size)
            }
        }
    }

    @Test
    fun lr2_dashboardMustHideUnknownPartner() = runBlocking {
        openEnv("lr2").use { env ->
            env.lifecycleCase { key, p ->
                val h = HeroId("WJ29003")
                val day = GameDate(200, 6, 14).gameDay
                env.db.relationshipDao().upsert(
                    RelationshipEntity(
                        campaignKey = key, heroAId = p.value, heroBId = h.value,
                        gameDay = day, favor = 800, favorBToA = 800,
                    ),
                )
                env.db.socialBondDao().insert(
                    SocialBondEntity(
                        campaignKey = key, heroAId = p.value, heroBId = h.value,
                        bondType = BondType.SWORN_BOND, startedDay = day,
                    ),
                )
                assertTrue(env.overview.journal(key, 1L, p).lookup!!.rows.none { it.partner.heroId == h })
                val leaked = env.overview.overview().relationships.filter {
                    it.heroA.heroId == h || it.heroB.heroId == h
                }
                assertTrue(leaked.isEmpty(), "Dashboard leaked: $leaked")
                assertTrue(env.db.relationshipDao().findActiveByCampaign(key).any { it.heroBId == h.value })
            }
        }
    }

    @Test
    fun lr1_lr3_lr2_positiveControlsDeceasedCrushBlockPostTickPromotionAndDashboardLimit50() = runBlocking {
        // 1. L-R1 controls: valid ACTIVE mark -> repeat -> unmark; DECEASED non-relative rejected for mark;
        //    legacy hidden crush hidden from crushes() yet removable via setCrush(false).
        openEnv("lr-controls").use { env ->
            val p = HeroId("WJ10001")
            val activeFriend = HeroId("WJ10020")
            val deadStranger = HeroId("WJ10888")
            val unborn = HeroId("WJ10250")
            val day14 = GameDate(200, 6, 14)
            val day15 = GameDate(200, 6, 15)

            val k = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(p, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = day14, playerHero = HeroRef(p, "Cao Cao"), sessionEpoch = 1L,
                ),
            ).campaignKey

            // Pre-tick legacy score for unborn (L-R3): hidden before DayTick (NPC pair activeFriend <-> unborn).
            env.db.relationshipDao().upsert(
                RelationshipEntity(
                    campaignKey = k.value, heroAId = activeFriend.value, heroBId = unborn.value,
                    gameDay = day14.gameDay, favor = 800, favorBToA = 800,
                ),
            )
            assertTrue(env.overview.journal(k.value, 1L, activeFriend).lookup!!.rows.isEmpty())

            // Day 14: activeFriend ACTIVE, deadStranger DECEASED, unborn still NOT_IN_PLAY.
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = day14,
                            heroes = listOf(HeroSnapshot(p, "Cao Cao"), HeroSnapshot(activeFriend, "Sun Quan")),
                            referencedHeroNames = mapOf(deadStranger to "Late Hero", unborn to "Sun Hao"),
                            deceasedHeroIds = setOf(deadStranger),
                        ),
                    ),
                ),
            )

            // DECEASED non-relative cannot be marked as Crush even though visible in Lookup.
            assertFalse(env.overview.journal(k.value, 1L, deadStranger).canMarkCrush)
            assertEquals(null, env.overview.setCrush(k.value, 1L, deadStranger, true))

            // Valid ACTIVE control: mark -> repeat mark -> unmark.
            assertTrue(env.overview.journal(k.value, 1L, activeFriend).canMarkCrush)
            val marked = env.overview.setCrush(k.value, 1L, activeFriend, true)!!
            assertTrue(marked.isCrush)
            assertEquals(listOf(activeFriend), marked.crushHeroIds)
            val repeated = env.overview.setCrush(k.value, 1L, activeFriend, true)!!
            assertEquals(1, env.db.playerCrushDao().findHeroIdsByCampaign(k.value).size)
            assertEquals(listOf(activeFriend), repeated.crushHeroIds)
            val unmarked = env.overview.setCrush(k.value, 1L, activeFriend, false)!!
            assertFalse(unmarked.isCrush)
            assertTrue(unmarked.crushHeroIds.isEmpty())

            // Legacy crush on hidden unborn: hidden from crushes(), yet removable via setCrush(false).
            env.db.playerCrushDao().upsert(
                PlayerCrushEntity(k.value, unborn.value, 1L),
            )
            assertTrue(env.overview.crushes(k.value, 1L).crushHeroIds.isEmpty())
            assertFalse(env.overview.journal(k.value, 1L, unborn).isCrush)
            assertTrue(env.overview.setCrush(k.value, 1L, unborn, false) != null)
            assertTrue(env.db.playerCrushDao().findHeroIdsByCampaign(k.value).isEmpty())

            // L-R2: Seed 55 high-scoring hidden pairs ahead of valid ACTIVE and DECEASED pairs.
            val batchRels = buildList {
                for (i in 1..55) {
                    add(
                        RelationshipEntity(
                            campaignKey = k.value, heroAId = p.value, heroBId = "WJ990${i.toString().padStart(2, '0')}",
                            gameDay = day14.gameDay, favor = 1900, favorBToA = 1900,
                        ),
                    )
                }
                add(
                    RelationshipEntity(
                        campaignKey = k.value, heroAId = p.value, heroBId = activeFriend.value,
                        gameDay = day14.gameDay, favor = 200, favorBToA = 200,
                    ),
                )
                add(
                    RelationshipEntity(
                        campaignKey = k.value, heroAId = p.value, heroBId = deadStranger.value,
                        gameDay = day14.gameDay, favor = 150, favorBToA = 150,
                    ),
                )
            }
            env.db.relationshipDao().upsertAll(batchRels)
            val dashRels = env.overview.overview().relationships
            assertEquals(2, dashRels.size, "Dashboard must apply limit 50 AFTER visibility filtering; got $dashRels")
            assertEquals("Sun Quan", dashRels.first { it.heroB.heroId == activeFriend }.heroB.name)
            assertEquals("Late Hero", dashRels.first { it.heroB.heroId == deadStranger }.heroB.name)

            // L-R3 promotion + rewind: Day 15 brings unborn into ACTIVE -> appears once with preserved score 800; rewind hides again.
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = day15,
                            heroes = listOf(HeroSnapshot(p, "Cao Cao"), HeroSnapshot(activeFriend, "Sun Quan"), HeroSnapshot(unborn, "Sun Hao")),
                            referencedHeroNames = mapOf(deadStranger to "Late Hero"),
                            deceasedHeroIds = setOf(deadStranger),
                        ),
                    ),
                ),
            )
            val rows15 = env.overview.journal(k.value, 1L, activeFriend).lookup!!.rows
            val promotedRow = rows15.single { it.partner.heroId == unborn }
            assertEquals(800, promotedRow.score?.metrics?.favor)
            env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(p, ScenarioId("S10102"), "Cao Cao", 155),
                    currentDate = day14, playerHero = HeroRef(p, "Cao Cao"), sessionEpoch = 2L,
                ),
            )
            assertTrue(env.overview.journal(k.value, 2L, activeFriend).lookup!!.rows.none { it.partner.heroId == unborn })
        }
    }

    private val player = HeroId("WJ10001")
    private val historical = HeroId("WJ10112")
    private val runtime = HeroId("WJ9")
    private val aliasDate = GameDate(200, 6, 14)

    private suspend fun Env.startAliasCampaign(): String {
        val key = session.syncSession(
            BridgeSyncSessionRequest(
                schemaVersion = ContractProtocol.VERSION,
                campaign = CampaignRef(player, ScenarioId("S10102"), "Cao Cao", 155),
                currentDate = aliasDate, playerHero = HeroRef(player, "Cao Cao"), sessionEpoch = 1L,
            ),
        ).campaignKey
        val tick = DayTickEvent(
            date = aliasDate,
            heroes = listOf(HeroSnapshot(player, "Cao Cao"), HeroSnapshot(runtime, "Cao Zhi")),
            deceasedHeroIds = setOf(historical),
            heroIdentities = NativeHeroIdentitySnapshot(mapOf(historical to runtime)),
        )
        processor.process(BridgeSendEventsRequest(campaignKey = key, sessionEpoch = 1L, batchSequence = 1L, events = listOf(tick)))
        return key.value
    }

    @Test
    fun dashboardUsesRuntimeScoreEvenWhenHistoricalRowRanksHigher() = runBlocking {
        openEnv("dashboard-alias").use { env ->
            val key = env.startAliasCampaign()
            suspend fun score(id: HeroId, points: Int) {
                env.db.relationshipDao().upsert(
                    RelationshipEntity(
                        campaignKey = key, heroAId = player.value, heroBId = id.value,
                        gameDay = aliasDate.gameDay, favor = points, favorBToA = 150,
                    ),
                )
            }
            score(historical, 900)
            score(runtime, 100)
            suspend fun dashboard() = env.overview.overview().relationships.single { it.heroB.heroId == runtime }
            val row = dashboard()
            assertEquals(player, row.heroA.heroId)
            assertEquals(100, row.metrics.favor)
            val lookup = env.overview.journal(key, 1L, player).lookup!!.rows.single { it.partner.heroId == runtime }
            assertEquals(lookup.score?.metrics, row.metrics)

            // A neutral forward score cannot inherit the alias score or reverse direction.
            score(runtime, 0)
            assertEquals(0, dashboard().metrics.favor)
            assertTrue(env.overview.journal(key, 1L, player).lookup!!.rows.none { it.partner.heroId == runtime })
        }
    }

    @Test
    fun dashboardRanksAliasBondsLikeLookupWithoutBorrowingHistoricalScores() = runBlocking {
        openEnv("dashboard-bonds").use { env ->
            val key = env.startAliasCampaign()
            val historicalRow = RelationshipEntity(
                campaignKey = key, heroAId = player.value, heroBId = historical.value,
                gameDay = aliasDate.gameDay, favor = 900,
            )
            env.db.relationshipDao().upsert(historicalRow)
            assertTrue(env.overview.overview().relationships.none { it.heroB.heroId == runtime })
            env.db.relationshipDao().upsert(historicalRow.copy(heroBId = runtime.value, favor = 100))
            for ((id, bond) in listOf(runtime to BondType.SPOUSE, historical to BondType.SWORN_BOND)) {
                env.db.socialBondDao().insert(
                    SocialBondEntity(
                        campaignKey = key, heroAId = player.value, heroBId = id.value,
                        bondType = bond, startedDay = aliasDate.gameDay,
                    ),
                )
            }
            val row = env.overview.overview().relationships.single { it.heroB.heroId == runtime }
            assertEquals(BondType.SPOUSE, row.bond)
            assertEquals(100, row.metrics.favor)
        }
    }

    @Test
    fun globalAndFilteredJournalsResolveLegacyCrushLikeScopedLookup() = runBlocking {
        openEnv("journal-alias").use { env ->
            val key = env.startAliasCampaign()
            val marks = env.db.playerCrushDao()
            for (id in listOf(historical, runtime)) {
                marks.upsert(PlayerCrushEntity(key, id.value, 1L))
                val expected = listOf(runtime)
                assertEquals(expected, env.overview.crushes(key, 1L).crushHeroIds)
                assertEquals(expected, env.overview.journal(key, 1L, runtime).crushHeroIds)
                assertEquals(expected, env.overview.journal(key, 1L, null).crushHeroIds)
                assertEquals(expected, env.overview.journal(key, 1L, null, listOf(player.value)).crushHeroIds)
                assertTrue(historical.value in marks.findHeroIdsByCampaign(key))
            }
        }
    }
}
