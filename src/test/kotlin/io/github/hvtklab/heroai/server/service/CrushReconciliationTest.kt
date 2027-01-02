package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.PromptPlayerChoiceCommand
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.ClanId
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.hero.HeroStats
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.session.ContractProtocol
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeClanSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeHouseholdSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MonthlyMajorEventsProcessor
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.HeroAiDatabase
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PlayerCrushEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrushReconciliationTest {
    private data class Harness(
        val db: HeroAiDatabase,
        val session: SessionService,
        val ingestion: GameEventProcessor,
        val overview: SocialOverviewService,
        val queue: CommandQueueService,
        val audits: MutableList<String>,
    )

    private fun openHarness(dbFile: File, failAfterTransaction: Boolean = false): Harness {
        val db = openHeroAiDatabase(dbFile.absolutePath)
        val baseTx = RoomTransactionRunner(db)
        val tx = if (!failAfterTransaction) {
            baseTx
        } else {
            object : TransactionRunner {
                override suspend fun <T> inTransaction(afterCommit: (T) -> Unit, block: suspend () -> T): T =
                    baseTx.inTransaction {
                        block()
                        throw IllegalStateException("simulated_post_sweep_failure")
                    }
            }
        }
        val audits = mutableListOf<String>()
        val capturingLogger = java.lang.reflect.Proxy.newProxyInstance(
            org.slf4j.Logger::class.java.classLoader,
            arrayOf(org.slf4j.Logger::class.java),
        ) { _, method, args ->
            when (method.name) {
                "isInfoEnabled", "isWarnEnabled", "isErrorEnabled", "isDebugEnabled" -> true
                "info", "warn", "error", "debug" -> {
                    val flat = args.orEmpty().flatMap { arg ->
                        if (arg is Array<*>) arg.map { it.toString() } else listOf(arg.toString())
                    }
                    audits += flat.joinToString(" ")
                    Unit
                }
                "getName" -> "CrushReconciliationTest"
                else -> null
            }
        } as org.slf4j.Logger
        var cmdSeq = 0
        val nextCmd = { CommandId("cmd-${++cmdSeq}") }
        val session = SessionService(
            db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
            pendingChoiceDao = db.pendingChoiceDao(),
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
            monthlyMajorEventsProcessor = MonthlyMajorEventsProcessor(random = Random(0), nextCommandId = nextCmd),
            pendingChoiceDao = db.pendingChoiceDao(),
            nextCommandId = nextCmd,
            bridgeSessionDao = db.bridgeSessionDao(),
            bondEvidenceDao = db.bondEvidenceDao(),
            socialBondDao = db.socialBondDao(),
            playerCrushDao = db.playerCrushDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
            organizationEvidenceDao = db.organizationEvidenceDao(),
            heroDirectoryDao = db.heroDirectoryDao(),
            log = capturingLogger,
        )
        val overview = SocialOverviewService(
            session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
            socialBondDao = db.socialBondDao(),
            playerCrushDao = db.playerCrushDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
            organizationEvidenceDao = db.organizationEvidenceDao(),
            heroDirectoryDao = db.heroDirectoryDao(),
        )
        val queue = CommandQueueService(db.pendingCommandDao(), tx, db.bridgeSessionDao())
        return Harness(db, session, ingestion, overview, queue, audits)
    }

    private fun syncReq(
        player: HeroId,
        scenario: String = "s190",
        date: GameDate = GameDate(190, 3, 1),
        epoch: Long = 1L,
    ) = BridgeSyncSessionRequest(
        schemaVersion = ContractProtocol.VERSION,
        campaign = CampaignRef(player, ScenarioId(scenario), "Player", 155),
        currentDate = date,
        playerHero = HeroRef(player, "Player"),
        sessionEpoch = epoch,
    )

    @Test
    fun legacyGraphOnlyCrushSweptOnFirstRoster() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f6-graph-only").toFile()
        val dbFile = File(dir, "memory.db")
        val p = HeroId("hero_p")
        val a = HeroId("hero_a")
        val b = HeroId("hero_b")
        val f = HeroId("hero_f")
        try {
            val h1 = openHarness(dbFile)
            val key = h1.session.syncSession(syncReq(p)).campaignKey
            // Seed legacy crushes A (graph sibling) and B (friend) directly via DAO.
            h1.db.playerCrushDao().upsert(PlayerCrushEntity(key.value, a.value, 1000L))
            h1.db.playerCrushDao().upsert(PlayerCrushEntity(key.value, b.value, 2000L))
            h1.db.close()

            // Reopen DB, read journal before first roster -> GET must NOT delete crushes
            // (and unverified/hidden hero before first roster is not exposed as isCrush until confirmed).
            val h2 = openHarness(dbFile)
            try {
                val beforeJournal = h2.overview.journal(key.value, 1L, a)
                assertFalse(beforeJournal.isCrush)
                assertEquals(setOf(a.value, b.value), h2.db.playerCrushDao().findHeroIdsByCampaign(key.value).toSet())

                // First roster tick confirms P and A share father F (no special_relations or relationship rows).
                h2.ingestion.process(
                    BridgeSendEventsRequest(
                        campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                        events = listOf(
                            DayTickEvent(
                                date = GameDate(190, 3, 2),
                                heroes = listOf(
                                    HeroSnapshot(p, "P", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                                    HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                                    HeroSnapshot(b, "B"),
                                    HeroSnapshot(f, "F"),
                                ),
                            ),
                        ),
                    ),
                )

                val remaining = h2.db.playerCrushDao().findHeroIdsByCampaign(key.value)
                assertEquals(listOf(b.value), remaining)
                assertTrue(h2.audits.any { it.contains("player_crush_reconcile") && it.contains("clearedCount=1") && it.contains(a.value) })

                val afterJournal = h2.overview.journal(key.value, 1L, a)
                assertFalse(afterJournal.isCrush)
                assertFalse(afterJournal.canMarkCrush)
                assertFalse(a in afterJournal.crushHeroIds)
                assertNull(h2.overview.setCrush(key.value, 1L, a, true))
            } finally {
                h2.db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun allowedRelativeAndClanPeerSurviveSweep() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f6-allowed-relatives").toFile()
        val dbFile = File(dir, "memory.db")
        val h = openHarness(dbFile)
        try {
            val p = HeroId("hero_p")
            val mom = HeroId("hero_mom")
            val dad = HeroId("hero_dad")
            val maternalGp = HeroId("hero_mgp")
            val paternalGp = HeroId("hero_pgp")
            val ggpM = HeroId("hero_ggpm")
            val ggpP = HeroId("hero_ggpp")
            val maternalUncleCousinParent = HeroId("hero_mucp")
            val paternalUncleCousinParent = HeroId("hero_pucp")
            val maternal1c1r = HeroId("hero_m1c1r") // maternal first cousin once removed -> ALLOWED by ProposalEligibility
            val paternal1c1r = HeroId("hero_p1c1r") // agnatic first cousin once removed -> BLOCKED by ProposalEligibility
            val clanPeer = HeroId("hero_clan_peer")
            val retainer = HeroId("hero_retainer")
            val clan = ClanId("GI_TEST")

            val key = h.session.syncSession(syncReq(p)).campaignKey
            for (target in listOf(maternal1c1r, paternal1c1r, clanPeer, retainer)) {
                h.db.playerCrushDao().upsert(PlayerCrushEntity(key.value, target.value, 5000L))
            }

            h.ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(p, "P", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(dad), mothers = setOf(mom)))),
                                HeroSnapshot(mom, "Mom", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(maternalGp)))),
                                HeroSnapshot(maternalGp, "MGp", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(ggpM)))),
                                HeroSnapshot(maternalUncleCousinParent, "MUcp", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(ggpM)))),
                                HeroSnapshot(maternal1c1r, "M1C1R", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(maternalUncleCousinParent)))),
                                HeroSnapshot(dad, "Dad", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(paternalGp)))),
                                HeroSnapshot(paternalGp, "PGp", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(ggpP)))),
                                HeroSnapshot(paternalUncleCousinParent, "PUcp", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(ggpP)))),
                                HeroSnapshot(paternal1c1r, "P1C1R", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(paternalUncleCousinParent)))),
                                HeroSnapshot(ggpM, "GGPM"),
                                HeroSnapshot(ggpP, "GGPP"),
                                HeroSnapshot(clanPeer, "ClanPeer"),
                                HeroSnapshot(retainer, "Retainer"),
                            ),
                            liveClans = mapOf(clan to NativeClanSnapshot(headHeroId = p, memberHeroIds = setOf(p, clanPeer))),
                            playerHousehold = NativeHouseholdSnapshot(p, retainerHeroIds = setOf(retainer)),
                        ),
                    ),
                ),
            )

            val remaining = h.db.playerCrushDao().findHeroIdsByCampaign(key.value).toSet()
            assertEquals(setOf(maternal1c1r.value, clanPeer.value, retainer.value), remaining)
            assertFalse(paternal1c1r.value in remaining)

            // Allowed relatives/peers can be unmarked and re-marked; blocked agnatic relative cannot be re-marked.
            for (target in listOf(maternal1c1r, clanPeer, retainer)) {
                assertNotNull(h.overview.setCrush(key.value, 1L, target, false))
                assertTrue(h.overview.journal(key.value, 1L, target).canMarkCrush)
                assertNotNull(h.overview.setCrush(key.value, 1L, target, true))
            }
            assertFalse(h.overview.journal(key.value, 1L, paternal1c1r).canMarkCrush)
            assertNull(h.overview.setCrush(key.value, 1L, paternal1c1r, true))
        } finally {
            h.db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun existingBondAndUnverifiedGuardsStillWin() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f6-special-guards").toFile()
        val dbFile = File(dir, "memory.db")
        val h = openHarness(dbFile)
        try {
            val p = HeroId("hero_p")
            val sworn = HeroId("hero_sworn")
            val deadParent = HeroId("hero_dead_parent")
            val unverifiedBond = HeroId("hero_unverified_bond")
            val widowedSpouse = HeroId("hero_widowed_spouse")
            val otherHero = HeroId("hero_other")
            val key = h.session.syncSession(syncReq(p)).campaignKey

            h.db.socialBondDao().insertAll(
                listOf(
                    SocialBondEntity(
                        campaignKey = key.value, heroAId = minOf(p.value, sworn.value), heroBId = maxOf(p.value, sworn.value),
                        bondType = BondType.SWORN_BOND, status = SocialBondStatus.ACTIVE,
                        source = SocialBondSource.NATIVE, startedDay = 1,
                    ),
                    // Widowed (ENDED) spouse does NOT block crush.
                    SocialBondEntity(
                        campaignKey = key.value, heroAId = minOf(p.value, widowedSpouse.value), heroBId = maxOf(p.value, widowedSpouse.value),
                        bondType = BondType.SPOUSE, status = SocialBondStatus.ENDED,
                        source = SocialBondSource.NATIVE, startedDay = 1, endedDay = 2,
                    ),
                    // UNVERIFIED legacy bond with player still blocks crush (C06).
                    SocialBondEntity(
                        campaignKey = key.value, heroAId = minOf(p.value, unverifiedBond.value), heroBId = maxOf(p.value, unverifiedBond.value),
                        bondType = BondType.BELOVED, status = SocialBondStatus.UNVERIFIED,
                        source = SocialBondSource.LEGACY, startedDay = 1,
                    ),
                ),
            )
            // Deceased blood relative stored in family_evidence_edges still blocks crush.
            h.db.familyEvidenceDao().insertEdges(
                listOf(
                    FamilyEvidenceEdgeEntity(
                        campaignKey = key.value, ownerId = p.value, targetId = deadParent.value,
                        source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS,
                        role = FamilyEdgeRole.FATHER, observedDay = 1,
                    ),
                ),
            )

            // Mark self is rejected; Unmark NPC works even before sweep.
            assertNull(h.overview.setCrush(key.value, 1L, p, true))
            assertFalse(h.overview.journal(key.value, 1L, p).canMarkCrush)
            h.db.playerCrushDao().upsert(PlayerCrushEntity(key.value, sworn.value, 10L))
            assertNotNull(h.overview.setCrush(key.value, 1L, sworn, false))
            assertNull(h.overview.setCrush(key.value, 1L, unverifiedBond, true))
            assertNull(h.overview.setCrush(key.value, 1L, deadParent, true))

            // Seed all five and run roster sweep.
            for (target in listOf(sworn, deadParent, unverifiedBond, widowedSpouse, otherHero)) {
                h.db.playerCrushDao().upsert(PlayerCrushEntity(key.value, target.value, 10L))
            }
            h.ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(p, "P"), HeroSnapshot(sworn, "Sworn"),
                                HeroSnapshot(unverifiedBond, "Unverified"), HeroSnapshot(otherHero, "Other"),
                            ),
                            deceasedHeroIds = setOf(deadParent, widowedSpouse),
                        ),
                    ),
                ),
            )

            val remaining = h.db.playerCrushDao().findHeroIdsByCampaign(key.value).toSet()
            assertEquals(setOf(widowedSpouse.value, otherHero.value), remaining)
        } finally {
            h.db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun deferredCrushIsRetainedUntilResolved() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f6-deferred").toFile()
        val dbFile = File(dir, "memory.db")
        val h = openHarness(dbFile)
        try {
            val p = HeroId("hero_p")
            val a = HeroId("hero_a")
            val key = h.session.syncSession(syncReq(p)).campaignKey
            h.db.playerCrushDao().upsert(PlayerCrushEntity(key.value, a.value, 100L))

            // Conflicting parent claim: P says A is BOTH father and mother -> quarantined relevant dispute -> DEFERRED.
            val disputedTick = DayTickEvent(
                date = GameDate(190, 3, 2),
                heroes = listOf(
                    HeroSnapshot(
                        p, "P",
                        nativeSocial = NativeSocialSnapshot(
                            liveFamily = NativeFamilySnapshot(fathers = setOf(a), mothers = setOf(a)),
                        ),
                    ),
                    HeroSnapshot(a, "A"),
                ),
            )
            h.ingestion.process(BridgeSendEventsRequest(campaignKey = key, sessionEpoch = 1L, batchSequence = 1L, events = listOf(disputedTick)))
            h.ingestion.process(BridgeSendEventsRequest(campaignKey = key, sessionEpoch = 1L, batchSequence = 2L, events = listOf(disputedTick.copy(date = GameDate(190, 3, 3)))))

            // While DEFERRED: record retained in DB, cannot Mark new, journal.canMarkCrush == false.
            assertEquals(listOf(a.value), h.db.playerCrushDao().findHeroIdsByCampaign(key.value))
            assertFalse(h.overview.journal(key.value, 1L, a).canMarkCrush)
            assertNull(h.overview.setCrush(key.value, 1L, a, true))

            // Branch 1: Resolve dispute to ALLOWED (both slots empty) -> record retained and canMarkCrush == true.
            h.ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 3L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 4),
                            heroes = listOf(
                                HeroSnapshot(p, "P", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = emptySet(), mothers = emptySet()))),
                                HeroSnapshot(a, "A"),
                            ),
                        ),
                    ),
                ),
            )
            assertEquals(listOf(a.value), h.db.playerCrushDao().findHeroIdsByCampaign(key.value))
            assertTrue(h.overview.journal(key.value, 1L, a).canMarkCrush)

            // Branch 2: Resolve to BLOCKED (confirmed father) -> deleted exactly once.
            h.ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 4L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 5),
                            heroes = listOf(
                                HeroSnapshot(p, "P", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(a), mothers = emptySet()))),
                                HeroSnapshot(a, "A"),
                            ),
                        ),
                    ),
                ),
            )
            assertTrue(h.db.playerCrushDao().findHeroIdsByCampaign(key.value).isEmpty())
            assertEquals(1, h.audits.count { it.contains("player_crush_reconcile") })
        } finally {
            h.db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun missingReadDoesNotErasePreference() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f6-missing-read").toFile()
        val dbFile = File(dir, "memory.db")
        val h = openHarness(dbFile)
        try {
            val p = HeroId("hero_p")
            val a = HeroId("hero_a")
            val key = h.session.syncSession(syncReq(p)).campaignKey
            h.db.playerCrushDao().upsert(PlayerCrushEntity(key.value, a.value, 100L))

            // Tick without roster -> does not erase preference.
            h.ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(DayTickEvent(date = GameDate(190, 3, 2), heroes = emptyList())),
                ),
            )
            assertEquals(listOf(a.value), h.db.playerCrushDao().findHeroIdsByCampaign(key.value))

            // Roster tick where A is off-roster and P's family slots are unavailable (null) -> does not erase preference.
            h.ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 3),
                            heroes = listOf(
                                HeroSnapshot(p, "P", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = null, mothers = null, siblings = null))),
                            ),
                        ),
                    ),
                ),
            )
            assertEquals(listOf(a.value), h.db.playerCrushDao().findHeroIdsByCampaign(key.value))
        } finally {
            h.db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun newKinshipSweepsMarkOnRosterTick() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-r3-sweep-roster").toFile()
        val dbFile = File(dir, "memory.db")
        val h = openHarness(dbFile)
        try {
            val p = HeroId("hero_p")
            val a = HeroId("hero_a")
            val f = HeroId("hero_f")
            val key = h.session.syncSession(syncReq(p)).campaignKey

            // Day 1: P and A have no kinship yet -> Mark A is valid.
            h.ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(DayTickEvent(GameDate(190, 3, 2), listOf(HeroSnapshot(p, "P"), HeroSnapshot(a, "A"), HeroSnapshot(f, "F")))),
                ),
            )
            assertNotNull(h.overview.setCrush(key.value, 1L, a, true))

            // Day 2 (roster tick): First confirmation of shared father F sweeps A in the same tick.
            h.ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 3),
                            heroes = listOf(
                                HeroSnapshot(p, "P", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                                HeroSnapshot(f, "F"),
                            ),
                        ),
                    ),
                ),
            )
            assertTrue(h.db.playerCrushDao().findHeroIdsByCampaign(key.value).isEmpty())
            assertEquals(1, h.audits.count { it.contains("player_crush_reconcile") })
        } finally {
            h.db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun noRosterTickDoesNotMutateCrushes() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-r3-no-roster").toFile()
        val dbFile = File(dir, "memory.db")
        val h = openHarness(dbFile)
        try {
            val p = HeroId("hero_p")
            val a = HeroId("hero_a")
            val f = HeroId("hero_f")
            val key = h.session.syncSession(syncReq(p, date = GameDate(190, 3, 15))).campaignKey

            // Persist prohibited kinship on day 190-3-16, then re-seed crush directly.
            h.ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 16),
                            heroes = listOf(
                                HeroSnapshot(p, "P", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                                HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                                HeroSnapshot(f, "F"),
                            ),
                        ),
                    ),
                ),
            )
            h.db.playerCrushDao().upsert(PlayerCrushEntity(key.value, a.value, 999L))

            // Month rollover (190-4-1) with empty roster must NOT mutate DB or create choices.
            h.ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(DayTickEvent(date = GameDate(190, 4, 1), heroes = emptyList())),
                ),
            )
            assertEquals(listOf(a.value), h.db.playerCrushDao().findHeroIdsByCampaign(key.value))
            assertTrue(h.db.pendingChoiceDao().findActiveUnresolved(key.value).isEmpty())
            assertTrue(h.queue.poll(key, 1L).commands.isEmpty())
        } finally {
            h.db.close()
            dir.deleteRecursively()
        }
    }

    // ---- R3.1 - R3.6: Monthly Love Rival integration tests ----

    private suspend fun setupMonthlyRivalFixture(
        h: Harness,
        seedCrush: Boolean,
        crushMarkedAt: Long = 7777L,
    ): io.github.hvtklab.heroai.contract.common.id.CampaignKey {
        val p = HeroId("hero_p")
        val a = HeroId("hero_a")
        val s = HeroId("hero_s")
        val start = GameDate(190, 3, 15)
        val key = h.session.syncSession(syncReq(p, date = start)).campaignKey
        h.db.relationshipDao().upsert(
            RelationshipEntity(
                campaignKey = key.value,
                heroAId = minOf(s.value, a.value),
                heroBId = maxOf(s.value, a.value),
                gameDay = start.gameDay,
                favor = 900,
                favorBToA = 900,
                stageAToB = RelationStage.GOOD_FRIEND,
                stageBToA = RelationStage.GOOD_FRIEND,
            ),
        )
        if (seedCrush) {
            h.db.playerCrushDao().upsert(PlayerCrushEntity(key.value, a.value, crushMarkedAt))
        }
        return key
    }

    private fun monthlyRivalRoster(
        playerSocial: NativeSocialSnapshot? = null,
        crushSocial: NativeSocialSnapshot? = null,
        extraHeroes: List<HeroSnapshot> = emptyList(),
    ): List<HeroSnapshot> {
        val faction = FactionId("han")
        return listOf(
            HeroSnapshot(
                heroId = HeroId("hero_p"), name = "Player", factionId = faction,
                gender = HeroGender.UNKNOWN, age = 25, stats = HeroStats(valor = 90),
                isPlayerCrush = false, nativeSocial = playerSocial,
            ),
            HeroSnapshot(
                heroId = HeroId("hero_s"), name = "Suitor", factionId = faction,
                gender = HeroGender.MALE, age = 28, stats = HeroStats(valor = 100),
                traits = listOf("LikeWine"), isPlayerCrush = false,
            ),
            HeroSnapshot(
                heroId = HeroId("hero_a"), name = "Crush", factionId = faction,
                gender = HeroGender.FEMALE, age = 20, isCivil = true,
                stats = HeroStats(intelligence = 88, charm = 98),
                traits = listOf("LikeWine"), isPlayerCrush = false, nativeSocial = crushSocial,
            ),
        ) + extraHeroes
    }

    private suspend fun loveRivalChoicesFor(h: Harness, campaignKey: String, suitor: HeroId, crush: HeroId): List<PendingChoiceContext.LoveRival> =
        h.db.pendingChoiceDao().findActiveUnresolved(campaignKey)
            .map { ContractJson.decodeFromString<PendingChoiceContext>(it.payloadJson) }
            .filterIsInstance<PendingChoiceContext.LoveRival>()
            .filter { it.suitorId == suitor && it.crushId == crush }

    @Test
    fun r3_1_allowedCrushTriggersLoveRivalOnMonthRollover() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-r3-1-allowed").toFile()
        val h = openHarness(File(dir, "memory.db"))
        try {
            val key = setupMonthlyRivalFixture(h, seedCrush = true, crushMarkedAt = 7777L)
            h.ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(DayTickEvent(GameDate(190, 4, 1), monthlyRivalRoster())),
                ),
            )

            // Crush retained with original timestamp; exactly 1 Love Rival pending choice and matching prompt command.
            assertEquals(listOf("hero_a"), h.db.playerCrushDao().findHeroIdsByCampaign(key.value))
            val choices = loveRivalChoicesFor(h, key.value, HeroId("hero_s"), HeroId("hero_a"))
            assertEquals(1, choices.size)
            val prompts = h.queue.poll(key, 1L).commands
                .filterIsInstance<PromptPlayerChoiceCommand>()
                .filter { it.commandId == choices.single().commandId }
            assertEquals(1, prompts.size)
            assertEquals("social.rival.choice.reject", prompts.single().choices[3].templateKey)
        } finally {
            h.db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun r3_2_unmarkedCrushDoesNotTriggerLoveRival() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-r3-2-unmarked").toFile()
        val h = openHarness(File(dir, "memory.db"))
        try {
            val key = setupMonthlyRivalFixture(h, seedCrush = false)
            h.ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(DayTickEvent(GameDate(190, 4, 1), monthlyRivalRoster())),
                ),
            )

            assertTrue(h.db.playerCrushDao().findHeroIdsByCampaign(key.value).isEmpty())
            assertTrue(loveRivalChoicesFor(h, key.value, HeroId("hero_s"), HeroId("hero_a")).isEmpty())
            val rivalPrompts = h.queue.poll(key, 1L).commands
                .filterIsInstance<PromptPlayerChoiceCommand>()
                .filter { it.choices.any { c -> c.templateKey == "social.rival.choice.reject" } }
            assertTrue(rivalPrompts.isEmpty())
        } finally {
            h.db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun r3_3_blockedKinshipSweepsBeforeMonthlyLoveRival() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-r3-3-blocked").toFile()
        val h = openHarness(File(dir, "memory.db"))
        try {
            val f = HeroId("hero_f")
            val key = setupMonthlyRivalFixture(h, seedCrush = true)
            val roster = monthlyRivalRoster(
                playerSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f))),
                crushSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f))),
                extraHeroes = listOf(HeroSnapshot(f, "Father")),
            )
            h.ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(DayTickEvent(GameDate(190, 4, 1), roster)),
                ),
            )

            assertTrue(h.db.playerCrushDao().findHeroIdsByCampaign(key.value).isEmpty())
            assertEquals(1, h.audits.count { it.contains("player_crush_reconcile") && it.contains("hero_a") })
            assertTrue(loveRivalChoicesFor(h, key.value, HeroId("hero_s"), HeroId("hero_a")).isEmpty())
            val rivalPrompts = h.queue.poll(key, 1L).commands
                .filterIsInstance<PromptPlayerChoiceCommand>()
                .filter { it.choices.any { c -> c.templateKey == "social.rival.choice.reject" } }
            assertTrue(rivalPrompts.isEmpty())
        } finally {
            h.db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun r3_4_deferredDisputeRetainsCrushButExcludesFromMonthlyLoveRival() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-r3-4-deferred").toFile()
        val h = openHarness(File(dir, "memory.db"))
        try {
            val a = HeroId("hero_a")
            val key = setupMonthlyRivalFixture(h, seedCrush = true)
            val roster = monthlyRivalRoster(
                playerSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(a), mothers = setOf(a))),
            )
            h.ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(DayTickEvent(GameDate(190, 4, 1), roster)),
                ),
            )

            // DEFERRED: retained in DB, no delete audit, AND excluded from Love Rival!
            assertEquals(listOf("hero_a"), h.db.playerCrushDao().findHeroIdsByCampaign(key.value))
            assertEquals(0, h.audits.count { it.contains("player_crush_reconcile") })
            assertTrue(loveRivalChoicesFor(h, key.value, HeroId("hero_s"), HeroId("hero_a")).isEmpty())
            val rivalPrompts = h.queue.poll(key, 1L).commands
                .filterIsInstance<PromptPlayerChoiceCommand>()
                .filter { it.choices.any { c -> c.templateKey == "social.rival.choice.reject" } }
            assertTrue(rivalPrompts.isEmpty())
        } finally {
            h.db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun r3_5_emptyRosterMonthRolloverRetainsCrushWithoutCreatingChoice() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-r3-5-empty-roster").toFile()
        val h = openHarness(File(dir, "memory.db"))
        try {
            val key = setupMonthlyRivalFixture(h, seedCrush = true)
            h.ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(DayTickEvent(GameDate(190, 4, 1), emptyList())),
                ),
            )

            assertEquals(listOf("hero_a"), h.db.playerCrushDao().findHeroIdsByCampaign(key.value))
            assertTrue(loveRivalChoicesFor(h, key.value, HeroId("hero_s"), HeroId("hero_a")).isEmpty())
            assertTrue(h.queue.poll(key, 1L).commands.isEmpty())
        } finally {
            h.db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun r3_6_replayMonthRolloverDoesNotDuplicateCommandsOrAudits() = runTest {
        val dirAllowed = Files.createTempDirectory("hvtk-69-r3-6-allowed").toFile()
        val hAllowed = openHarness(File(dirAllowed, "memory.db"))
        try {
            val key = setupMonthlyRivalFixture(hAllowed, seedCrush = true)
            val batch = BridgeSendEventsRequest(
                campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                events = listOf(DayTickEvent(GameDate(190, 4, 1), monthlyRivalRoster())),
            )
            hAllowed.ingestion.process(batch)
            val firstChoiceId = loveRivalChoicesFor(hAllowed, key.value, HeroId("hero_s"), HeroId("hero_a")).single().commandId
            hAllowed.ingestion.process(batch)
            val replayChoices = loveRivalChoicesFor(hAllowed, key.value, HeroId("hero_s"), HeroId("hero_a"))
            assertEquals(listOf(firstChoiceId), replayChoices.map { it.commandId })
            val polledIds = hAllowed.queue.poll(key, 1L).commands.filterIsInstance<PromptPlayerChoiceCommand>().map { it.commandId }
            assertEquals(listOf(firstChoiceId), polledIds)
        } finally {
            hAllowed.db.close()
            dirAllowed.deleteRecursively()
        }

        val dirBlocked = Files.createTempDirectory("hvtk-69-r3-6-blocked").toFile()
        val hBlocked = openHarness(File(dirBlocked, "memory.db"))
        try {
            val f = HeroId("hero_f")
            val key = setupMonthlyRivalFixture(hBlocked, seedCrush = true)
            val batch = BridgeSendEventsRequest(
                campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                events = listOf(
                    DayTickEvent(
                        GameDate(190, 4, 1),
                        monthlyRivalRoster(
                            playerSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f))),
                            crushSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f))),
                            extraHeroes = listOf(HeroSnapshot(f, "Father")),
                        ),
                    ),
                ),
            )
            hBlocked.ingestion.process(batch)
            hBlocked.ingestion.process(batch)
            assertEquals(1, hBlocked.audits.count { it.contains("player_crush_reconcile") })
            assertTrue(hBlocked.db.playerCrushDao().findHeroIdsByCampaign(key.value).isEmpty())
            assertTrue(loveRivalChoicesFor(hBlocked, key.value, HeroId("hero_s"), HeroId("hero_a")).isEmpty())
        } finally {
            hBlocked.db.close()
            dirBlocked.deleteRecursively()
        }
    }

    @Test
    fun reconcileIsIdempotentAndCampaignScoped() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f6-idempotent-scoped").toFile()
        val dbFile = File(dir, "memory.db")
        val p = HeroId("hero_p")
        val a = HeroId("hero_a")
        val f = HeroId("hero_f")
        try {
            val h1 = openHarness(dbFile)
            val key1 = h1.session.syncSession(syncReq(p, scenario = "s190", epoch = 1L)).campaignKey
            val key2 = h1.session.syncSession(syncReq(p, scenario = "s194", epoch = 2L)).campaignKey
            h1.db.playerCrushDao().upsert(PlayerCrushEntity(key1.value, a.value, 100L))
            h1.db.playerCrushDao().upsert(PlayerCrushEntity(key2.value, a.value, 200L))

            // Switch back to campaign 1 (epoch 3) and sweep campaign 1 only.
            h1.session.syncSession(syncReq(p, scenario = "s190", epoch = 3L))
            val batch = BridgeSendEventsRequest(
                campaignKey = key1, sessionEpoch = 3L, batchSequence = 1L,
                events = listOf(
                    DayTickEvent(
                        date = GameDate(190, 3, 2),
                        heroes = listOf(
                            HeroSnapshot(p, "P", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                            HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                            HeroSnapshot(f, "F"),
                        ),
                    ),
                ),
            )
            h1.ingestion.process(batch)
            // Replay same batch + ingest next day tick -> idempotent, no duplicate reconcile audit.
            h1.ingestion.process(batch)
            h1.ingestion.process(batch.copy(batchSequence = 2L, events = listOf((batch.events.single() as DayTickEvent).copy(date = GameDate(190, 3, 3)))))

            assertEquals(1, h1.audits.count { it.contains("player_crush_reconcile") })
            assertTrue(h1.db.playerCrushDao().findHeroIdsByCampaign(key1.value).isEmpty())
            assertEquals(listOf(a.value), h1.db.playerCrushDao().findHeroIdsByCampaign(key2.value))
            h1.db.close()

            // Reopen DB and confirm persistence.
            val h2 = openHarness(dbFile)
            try {
                assertTrue(h2.db.playerCrushDao().findHeroIdsByCampaign(key1.value).isEmpty())
                assertEquals(listOf(a.value), h2.db.playerCrushDao().findHeroIdsByCampaign(key2.value))
            } finally {
                h2.db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun failedTickDoesNotLoseCrush() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f6-rollback").toFile()
        val dbFile = File(dir, "memory.db")
        val p = HeroId("hero_p")
        val a = HeroId("hero_a")
        val f = HeroId("hero_f")
        try {
            val hSetup = openHarness(dbFile)
            val key = hSetup.session.syncSession(syncReq(p)).campaignKey
            hSetup.db.playerCrushDao().upsert(PlayerCrushEntity(key.value, a.value, 100L))
            hSetup.db.close()

            val batch = BridgeSendEventsRequest(
                campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                events = listOf(
                    DayTickEvent(
                        date = GameDate(190, 3, 2),
                        heroes = listOf(
                            HeroSnapshot(p, "P", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                            HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(f)))),
                            HeroSnapshot(f, "F"),
                        ),
                    ),
                ),
            )

            // Failing transaction rolls back crush deletion.
            val hFail = openHarness(dbFile, failAfterTransaction = true)
            try {
                assertFailsWith<IllegalStateException> { hFail.ingestion.process(batch) }
                assertEquals(listOf(a.value), hFail.db.playerCrushDao().findHeroIdsByCampaign(key.value))
            } finally {
                hFail.db.close()
            }

            // Retry succeeds and deletes exactly once.
            val hRetry = openHarness(dbFile)
            try {
                hRetry.ingestion.process(batch)
                assertTrue(hRetry.db.playerCrushDao().findHeroIdsByCampaign(key.value).isEmpty())
                assertEquals(1, hRetry.audits.count { it.contains("player_crush_reconcile") })
            } finally {
                hRetry.db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun journalMarkAndBridgeAgree() = runTest {
        val dir = Files.createTempDirectory("hvtk-69-f6-agreement").toFile()
        val dbFile = File(dir, "memory.db")
        val h = openHarness(dbFile)
        try {
            val p = HeroId("hero_p")
            val ok = HeroId("hero_ok")
            val blocked = HeroId("hero_blocked")
            val deferred = HeroId("hero_deferred")
            val key = h.session.syncSession(syncReq(p)).campaignKey

            h.ingestion.process(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(
                                    p, "P",
                                    nativeSocial = NativeSocialSnapshot(
                                        liveFamily = NativeFamilySnapshot(
                                            fathers = setOf(blocked, deferred),
                                            mothers = setOf(deferred),
                                        ),
                                    ),
                                ),
                                HeroSnapshot(ok, "Ok"),
                                HeroSnapshot(blocked, "Blocked"),
                                HeroSnapshot(deferred, "Deferred"),
                            ),
                        ),
                    ),
                ),
            )

            // Global journal never grants canMarkCrush.
            assertFalse(h.overview.journal(key.value, 1L, heroId = null).canMarkCrush)
            // Self never grants canMarkCrush.
            assertFalse(h.overview.journal(key.value, 1L, p).canMarkCrush)
            assertNull(h.overview.setCrush(key.value, 1L, p, true))
            // ALLOWED agrees between journal and setCrush.
            assertTrue(h.overview.journal(key.value, 1L, ok).canMarkCrush)
            assertNotNull(h.overview.setCrush(key.value, 1L, ok, true))
            assertNotNull(h.overview.setCrush(key.value, 1L, ok, false))
            // BLOCKED agrees.
            assertFalse(h.overview.journal(key.value, 1L, blocked).canMarkCrush)
            assertNull(h.overview.setCrush(key.value, 1L, blocked, true))
            // DEFERRED agrees.
            assertFalse(h.overview.journal(key.value, 1L, deferred).canMarkCrush)
            assertNull(h.overview.setCrush(key.value, 1L, deferred, true))
        } finally {
            h.db.close()
            dir.deleteRecursively()
        }
    }
}
