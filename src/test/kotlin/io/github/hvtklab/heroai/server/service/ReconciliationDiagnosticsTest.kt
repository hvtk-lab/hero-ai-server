package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.session.ContractProtocol
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationLevel
import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.SocialDayTickCoordinator
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MonthlyMajorEventsProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.VanillaVerificationFailure
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.entity.PendingChoiceEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PlayerCrushEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.slf4j.Logger

class ReconciliationDiagnosticsTest {
    private data class LogRecord(val level: String, val message: String)

    private fun recordingLogger(debugEnabled: Boolean): Pair<Logger, MutableList<LogRecord>> {
        val records = mutableListOf<LogRecord>()
        val logger = Proxy.newProxyInstance(
            Logger::class.java.classLoader,
            arrayOf(Logger::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getName" -> "HVTK-ReconcileDiagTest"
                "isDebugEnabled" -> debugEnabled
                "isTraceEnabled", "isInfoEnabled", "isWarnEnabled", "isErrorEnabled" -> true
                "trace", "debug", "info", "warn", "error" -> {
                    val msg = args?.firstOrNull { it is String } as? String
                    if (msg != null) records += LogRecord(method.name.uppercase(), msg)
                    Unit
                }
                else -> null
            }
        } as Logger
        return logger to records
    }

    @Test
    fun d1_1_and_d1_2_outgoingSummarySkippedWhenOnlyKeptNativeBondsAndEmittedOnceWithAllEightCounters() {
        val (logger, _) = recordingLogger(debugEnabled = false)
        val audits = mutableListOf<String>()
        val diag = ReconciliationDiagnostics("cmp-1", 70750, logger, audits::add)

        // D1.1: Empty diff or only keptNativeBonds -> no audit emitted.
        diag.onOutgoing(NativeOutgoingSyncDiff())
        diag.onOutgoing(NativeOutgoingSyncDiff(keptNativeBonds = 7))
        assertTrue(audits.isEmpty())

        // D1.2: Any active counter (including restoredHostileStances) emits one summary with all 8 counters.
        diag.onOutgoing(
            NativeOutgoingSyncDiff(
                legacyNegativeSweeps = 1,
                legacyPositiveFloors = 2,
                revokedGhostBonds = 3,
                restoredHostileStances = 4,
                liveDrops = 5,
                liveRises = 6,
                keptNativeBonds = 7,
                normalizedUnmarriedLovers = 8,
            ),
        )
        assertEquals(
            listOf(
                "native_outgoing_reconcile gameDay=70750 legacyNegativeSweeps=1 legacyPositiveFloors=2 " +
                    "revokedGhostBonds=3 restoredHostileStances=4 liveDrops=5 liveRises=6 " +
                    "keptNativeBonds=7 normalizedUnmarriedLovers=8",
            ),
            audits,
        )
    }

    @Test
    fun d2_1_and_d2_2_bondConflictTypedDetectionOrderAndFormattingIncludingDeath() {
        val player = HeroId("player")
        val a = HeroId("hero_a")
        val b = HeroId("hero_b")

        // D2.1: Reversed roster and observation directions yield identical canonical pair, sorted claims, and winner.
        val snapA = HeroSnapshot(
            a, "A",
            nativeSocial = NativeSocialSnapshot(
                bonds = NativeBondSnapshot(sworn = setOf(b), romance = mapOf(b to BondType.LOVER), spouse = emptySet()),
            ),
        )
        val snapB = HeroSnapshot(
            b, "B",
            nativeSocial = NativeSocialSnapshot(
                bonds = NativeBondSnapshot(sworn = emptySet(), romance = mapOf(a to BondType.BELOVED), spouse = emptySet()),
            ),
        )
        val forward = SocialBondReconciler.reconcile("c1", player, 100, listOf(snapA, snapB), emptyList())
        val reversed = SocialBondReconciler.reconcile("c1", player, 100, listOf(snapB, snapA), emptyList())
        assertEquals(forward.conflicts, reversed.conflicts)
        assertEquals(1, forward.conflicts.size)
        val conflict = forward.conflicts.single()
        assertEquals(HeroPair.of(a, b), conflict.pair)
        assertEquals(setOf(BondType.SWORN_BOND, BondType.LOVER, BondType.BELOVED), conflict.claims)
        assertEquals(BondType.BELOVED, conflict.winner)

        val (logger, _) = recordingLogger(debugEnabled = false)
        val audits = mutableListOf<String>()
        ReconciliationDiagnostics("c1", 100, logger, audits::add).onBondConflicts(forward.conflicts)
        assertEquals(
            listOf("bond_claim_conflict gameDay=100 pair=hero_a:hero_b claims=BELOVED,LOVER,SWORN_BOND winner=BELOVED"),
            audits,
        )

        // D2.2: Single claim and duplicate same claim produce zero conflicts.
        val sameClaimA = HeroSnapshot(a, "A", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(b))))
        val sameClaimB = HeroSnapshot(b, "B", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(a))))
        assertTrue(SocialBondReconciler.reconcile("c1", player, 100, listOf(sameClaimA), emptyList()).conflicts.isEmpty())
        assertTrue(SocialBondReconciler.reconcile("c1", player, 100, listOf(sameClaimA, sameClaimB), emptyList()).conflicts.isEmpty())

        // D2.2: Competing claims + confirmed death keeps conflict AND closes/records PARTNER_DIED.
        val withDeath = SocialBondReconciler.reconcile(
            "c1", player, 100, listOf(snapA, snapB), emptyList(), deceasedHeroIds = setOf(b),
        )
        assertEquals(forward.conflicts, withDeath.conflicts)
        assertEquals(SocialBondEndReason.PARTNER_DIED, withDeath.inserts.single().endReason)
        assertEquals(SocialBondStatus.ENDED, withDeath.inserts.single().status)
    }

    @Test
    fun d3_1_kinshipPlannedFormatterNeverInvokedWhenDebugDisabled() {
        var formatterCalls = 0
        val spyFormatter: (Int, PlannedKinshipRepair) -> String = { day, item ->
            formatterCalls++
            ReconciliationDiagnostics.defaultFormatPlannedRepair(day, item)
        }
        val planned = listOf(
            PlannedKinshipRepair(BondType.SWORN_BOND, native = true),
            PlannedKinshipRepair(BondType.BELOVED, native = false),
        )

        val (offLogger, offRecords) = recordingLogger(debugEnabled = false)
        ReconciliationDiagnostics("c1", 50, offLogger, {}, formatPlannedRepair = spyFormatter).onKinshipPlan(planned)
        assertEquals(0, formatterCalls, "DEBUG off must never invoke planned repair formatter")
        assertTrue(offRecords.isEmpty())

        val (onLogger, onRecords) = recordingLogger(debugEnabled = true)
        ReconciliationDiagnostics("c1", 50, onLogger, {}, formatPlannedRepair = spyFormatter).onKinshipPlan(planned)
        assertEquals(2, formatterCalls)
        assertEquals(
            listOf(
                LogRecord("DEBUG", "kinship_repair_planned gameDay=50 bond=SWORN_BOND native=true"),
                LogRecord("DEBUG", "kinship_repair_planned gameDay=50 bond=BELOVED native=false"),
            ),
            onRecords,
        )
    }

    @Test
    fun d3_2_and_d4_5_debugOffAndOnProduceIdenticalStateWithSeparatedPlannedCommittedQueuedAndWithdrawals() = runBlocking {
        data class RunOutcome(
            val logs: List<LogRecord>,
            val bonds: List<SocialBondEntity>,
            val commands: List<String>,
            val crushes: List<String>,
            val choices: List<String>,
            val memories: List<String>,
            val journalText: String,
        )

        suspend fun runScenario(debugEnabled: Boolean, captureId: String?): RunOutcome {
            val dir = Files.createTempDirectory("d3-d4-scenario").toFile()
            val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
            try {
                val tx = RoomTransactionRunner(db)
                val (logger, records) = recordingLogger(debugEnabled)
                val proofs = ScenarioProofStore()
                var cmdSeq = 0
                val nextId = { CommandId("cmd-${++cmdSeq}") }
                var stageTickNs = 0L
                val stageClock = {
                    stageTickNs += 2_000_000L
                    stageTickNs
                }
                val session = SessionService(
                    db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                    bridgeSessionDao = db.bridgeSessionDao(),
                )
                val processor = GameEventProcessor(
                    db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                    BattleBondProcessor(Random(1), nextId), DailySocialProcessor(random = Random(1), nextCommandId = nextId),
                    MonthlyDecayProcessor(nextId), tx,
                    monthlyMajorEventsProcessor = MonthlyMajorEventsProcessor(random = Random(1), nextCommandId = nextId),
                    pendingChoiceDao = db.pendingChoiceDao(), nextCommandId = nextId,
                    bridgeSessionDao = db.bridgeSessionDao(), playerCrushDao = db.playerCrushDao(),
                    bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(),
                    nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
                    familyEvidenceDao = db.familyEvidenceDao(), organizationEvidenceDao = db.organizationEvidenceDao(),
                    heroDirectoryDao = db.heroDirectoryDao(), log = logger, scenarioProofs = proofs,
                    stageClock = stageClock,
                )
                val overview = SocialOverviewService.fromDatabase(db, session, tx, proofs)
                val player = HeroId("p")
                val father = HeroId("f")
                val son = HeroId("s")
                val localFather = HeroId("lf")
                val localSon = HeroId("ls")
                val crushTarget = HeroId("c")
                val day1 = GameDate(190, 3, 15)
                val key = session.syncSession(
                    BridgeSyncSessionRequest(
                        schemaVersion = ContractProtocol.VERSION,
                        campaign = CampaignRef(player, ScenarioId("test"), "Player", 155),
                        currentDate = day1, playerHero = HeroRef(player, "Player"), sessionEpoch = 1L,
                    ),
                ).campaignKey

                // Local repair target (episode exists, native sworn slot is empty on both sides -> local committed).
                val localPair = HeroPair.of(localFather, localSon)
                db.socialBondDao().insert(SocialBondEntity(
                    campaignKey = key.value, heroAId = localPair.heroA.value, heroBId = localPair.heroB.value,
                    bondType = BondType.SWORN_BOND, status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.SIMULATION, startedDay = day1.gameDay - 5,
                ))
                // Player crush on crushTarget who is player's father -> cleared by reconcileCrush.
                db.playerCrushDao().upsert(PlayerCrushEntity(key.value, crushTarget.value))
                // Open proposal for player + crushTarget (kinship) -> withdrawn by withdrawChoices.
                val proposal = PendingChoiceContext.Proposal(
                    commandId = CommandId("choice-1"),
                    npcId = crushTarget,
                    npcName = "CrushFather",
                    kind = ProposalKind.CONFESS,
                    effectivePoints = 1500,
                    totalCompat = 40,
                )
                db.pendingChoiceDao().upsertAll(listOf(
                    PendingChoiceEntity(key.value, "choice-1", day1.gameDay - 1, ContractJson.encodeToString<PendingChoiceContext>(proposal)),
                ))

                val heroes = listOf(
                    HeroSnapshot(
                        player, "Player", age = 25, gender = HeroGender.MALE,
                        nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(crushTarget))),
                    ),
                    HeroSnapshot(crushTarget, "CrushFather", age = 50, gender = HeroGender.MALE),
                    // Native repair target (father <-> son sworn in native slot).
                    HeroSnapshot(
                        father, "Father", age = 50, gender = HeroGender.MALE,
                        nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(son), romance = emptyMap(), spouse = emptySet())),
                    ),
                    HeroSnapshot(
                        son, "Son", age = 25, gender = HeroGender.MALE,
                        nativeSocial = NativeSocialSnapshot(
                            liveFamily = NativeFamilySnapshot(fathers = setOf(father)),
                            bonds = NativeBondSnapshot(sworn = setOf(father), romance = emptyMap(), spouse = emptySet()),
                        ),
                    ),
                    // Local repair target (empty sworn slot confirms absent natively -> committed locally).
                    HeroSnapshot(
                        localFather, "LocalFather", age = 50, gender = HeroGender.MALE,
                        nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = emptySet())),
                    ),
                    HeroSnapshot(
                        localSon, "LocalSon", age = 25, gender = HeroGender.MALE,
                        nativeSocial = NativeSocialSnapshot(
                            liveFamily = NativeFamilySnapshot(fathers = setOf(localFather)),
                            bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = emptySet()),
                        ),
                    ),
                )
                processor.process(
                    BridgeSendEventsRequest(
                        campaignKey = key,
                        sessionEpoch = 1L,
                        batchSequence = 1L,
                        events = listOf(DayTickEvent(day1, heroes, repairSnapshotId = captureId)),
                    ),
                )
                val journal = overview.journal(key.value, 1L, player)
                return RunOutcome(
                    logs = records,
                    bonds = db.socialBondDao().findAllByCampaign(key.value),
                    commands = db.pendingCommandDao().findUnacked(key.value).map { it.commandId },
                    crushes = db.playerCrushDao().findHeroIdsByCampaign(key.value),
                    choices = db.pendingChoiceDao().findActiveUnresolved(key.value).map { it.commandId },
                    memories = db.memoryDao().findActiveByCampaign(key.value).map { it.content },
                    journalText = ContractJson.encodeToString(journal),
                )
            } finally {
                db.close()
                dir.deleteRecursively()
            }
        }

        val infoRun = runScenario(debugEnabled = false, captureId = "cap-1")
        val debugRun = runScenario(debugEnabled = true, captureId = "cap-1")
        val noCaptureRun = runScenario(debugEnabled = true, captureId = null)

        // D4.5: INFO and DEBUG produce identical DB, commands, crushes, choices, memories, and journal.
        assertEquals(infoRun.bonds, debugRun.bonds)
        assertEquals(infoRun.commands, debugRun.commands)
        assertEquals(infoRun.crushes, debugRun.crushes)
        assertEquals(infoRun.choices, debugRun.choices)
        assertEquals(infoRun.memories, debugRun.memories)
        assertEquals(infoRun.journalText, debugRun.journalText)
        assertFalse(debugRun.journalText.contains("reconciliation_stages"))
        assertFalse(debugRun.journalText.contains("kinship_repair_planned"))

        // INFO audit lines match identically between DEBUG off and DEBUG on.
        assertEquals(
            infoRun.logs.filter { it.level == "INFO" },
            debugRun.logs.filter { it.level == "INFO" },
        )
        // DEBUG off emits zero DEBUG logs.
        assertTrue(infoRun.logs.none { it.level == "DEBUG" })

        // D3.2: With captureId, DEBUG has planned(native=true & native=false), INFO has committed (local) + queued (native).
        val debugPlanned = debugRun.logs.filter { it.level == "DEBUG" && it.message.startsWith("kinship_repair_planned ") }
        assertEquals(2, debugPlanned.size)
        assertTrue(debugPlanned.any { it.message.contains("native=true") })
        assertTrue(debugPlanned.any { it.message.contains("native=false") })
        assertEquals(1, debugRun.logs.count { it.level == "INFO" && it.message.startsWith("kinship_repair_committed ") })
        assertEquals(1, debugRun.logs.count { it.level == "INFO" && it.message.startsWith("kinship_repair_queued ") })
        assertEquals(1, debugRun.logs.count { it.level == "INFO" && it.message.startsWith("player_crush_reconcile ") })
        assertEquals(1, debugRun.logs.count { it.level == "INFO" && it.message.startsWith("proposal_withdrawn ") })

        // D3.2: Without captureId, native repair is still planned (DEBUG) but NOT queued (no kinship_repair_queued).
        assertEquals(2, noCaptureRun.logs.count { it.level == "DEBUG" && it.message.startsWith("kinship_repair_planned ") })
        assertEquals(1, noCaptureRun.logs.count { it.level == "INFO" && it.message.startsWith("kinship_repair_committed ") })
        assertEquals(0, noCaptureRun.logs.count { it.level == "INFO" && it.message.startsWith("kinship_repair_queued ") })

        // D4.1: Exact 10 stage marks in order on DEBUG run.
        val stagesLog = debugRun.logs.single { it.level == "DEBUG" && it.message.startsWith("reconciliation_stages ") }.message
        assertTrue(
            stagesLog.contains(
                "stageMs=recordObservations:2,loadWorld:2,nativeDiagnostics:2,reconcileBonds:2," +
                    "reconcileNativeOutgoing:2,reconcileCrush:2,seedHistory:2,repairKinship:2," +
                    "applyFriendshipCap:2,withdrawChoices:2",
            ),
            stagesLog,
        )
    }

    @Test
    fun d4_2_debugOffDoesNotReadStageClockAndStillEmitsScenarioProofWarning() {
        var stageClockReads = 0
        val (logger, records) = recordingLogger(debugEnabled = false)
        val diag = ReconciliationDiagnostics(
            campaignKey = "cmp-proof",
            gameDay = 70700,
            log = logger,
            appendAudit = {},
            stageClock = {
                stageClockReads++
                stageClockReads * 1_000_000L
            },
        )
        diag.markStage("recordObservations")
        diag.onScenarioProofRejected(VanillaVerificationFailure.CATALOGUE_HASH_MISMATCH)
        diag.onStagesComplete(pairVerdicts = 3)

        assertEquals(0, stageClockReads, "stageClock must not be read when DEBUG is disabled")
        assertEquals(
            listOf(LogRecord("WARN", "scenario_proof_rejected campaignKey=cmp-proof gameDay=70700 reason=CATALOGUE_HASH_MISMATCH")),
            records,
        )
    }

    @Test
    fun d4_3_and_d4_4_rollbackSuppressesInfoAuditsRetryEmitsOnceAndMultiTickBatchResetsTiming() = runBlocking {
        val dir = Files.createTempDirectory("d4-3-4-rollback").toFile()
        val db = openHeroAiDatabase(File(dir, "memory.db").absolutePath)
        try {
            val rawTx = RoomTransactionRunner(db)
            var failNextTx = false
            val tx = object : TransactionRunner {
                override suspend fun <T> inTransaction(afterCommit: (T) -> Unit, block: suspend () -> T): T =
                    rawTx.inTransaction(afterCommit = afterCommit) {
                        val result = block()
                        if (failNextTx) {
                            failNextTx = false
                            throw IllegalStateException("injected failure before commit")
                        }
                        result
                    }
            }
            val (logger, records) = recordingLogger(debugEnabled = true)
            val proofs = ScenarioProofStore()
            var stageClockNs = 0L
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
            )
            val processor = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(Random(1)), DailySocialProcessor(random = Random(1)),
                MonthlyDecayProcessor(), tx,
                pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
                playerCrushDao = db.playerCrushDao(), bondEvidenceDao = db.bondEvidenceDao(),
                socialBondDao = db.socialBondDao(), nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
                familyEvidenceDao = db.familyEvidenceDao(), organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(), log = logger, scenarioProofs = proofs,
                stageClock = {
                    stageClockNs += 1_000_000L
                    stageClockNs
                },
            )
            val player = HeroId("p")
            val a = HeroId("a")
            val b = HeroId("b")
            val day15 = GameDate(190, 3, 15)
            val day16 = GameDate(190, 3, 16)
            val key = session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("test"), "Player", 155),
                    currentDate = day15, playerHero = HeroRef(player, "Player"), sessionEpoch = 1L,
                ),
            ).campaignKey

            val conflictHeroes = listOf(
                HeroSnapshot(
                    a, "A",
                    nativeSocial = NativeSocialSnapshot(
                        bonds = NativeBondSnapshot(sworn = setOf(b), romance = mapOf(b to BondType.BELOVED), spouse = emptySet()),
                    ),
                ),
                HeroSnapshot(b, "B"),
            )
            val profile = NativeScenarioProfileSnapshot(profileId = "p1", heroCatalogueSha256 = "h1")
            val batch1 = BridgeSendEventsRequest(
                campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                events = listOf(DayTickEvent(day15, conflictHeroes, scenarioProfile = profile)),
            )

            // D4.3: Injected failure before commit -> rollback suppresses INFO audit and proof publication.
            failNextTx = true
            assertFailsWith<IllegalStateException> { processor.process(batch1) }
            assertTrue(records.none { it.level == "INFO" && it.message.startsWith("bond_claim_conflict ") })
            assertNull(proofs.profileFor(key.value, 1L, day15.gameDay))

            // Retry commits and emits INFO once with sessionEpoch=1 batchSequence=1.
            processor.process(batch1)
            val conflictInfos = records.filter { it.level == "INFO" && it.message.startsWith("bond_claim_conflict ") }
            assertEquals(1, conflictInfos.size)
            assertTrue(conflictInfos.single().message.endsWith("sessionEpoch=1 batchSequence=1"))
            assertEquals(profile, proofs.profileFor(key.value, 1L, day15.gameDay))

            // Duplicate batch does not re-emit mutation audit.
            processor.process(batch1)
            assertEquals(1, records.count { it.level == "INFO" && it.message.startsWith("bond_claim_conflict ") })

            // D4.4: Two ticks in one batch reset stage timing per tick and tag audits with batchSequence=2.
            records.clear()
            val batch2 = BridgeSendEventsRequest(
                campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                events = listOf(
                    DayTickEvent(day15, conflictHeroes),
                    DayTickEvent(day16, emptyList()),
                ),
            )
            processor.process(batch2)
            val stageLogs = records.filter { it.level == "DEBUG" && it.message.startsWith("reconciliation_stages ") }
            assertEquals(2, stageLogs.size)
            assertTrue(stageLogs[0].message.contains("gameDay=${day15.gameDay}"))
            assertTrue(stageLogs[1].message.contains("gameDay=${day16.gameDay}"))
            val batch2Conflicts = records.filter { it.level == "INFO" && it.message.startsWith("bond_claim_conflict ") }
            assertEquals(1, batch2Conflicts.size)
            assertTrue(batch2Conflicts.single().message.endsWith("sessionEpoch=1 batchSequence=2"))
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }
}
