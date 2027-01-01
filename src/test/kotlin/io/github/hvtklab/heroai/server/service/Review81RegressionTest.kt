package io.github.hvtklab.heroai.server.service

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.BondRepairResult
import io.github.hvtklab.heroai.contract.command.BondRepairStatus
import io.github.hvtklab.heroai.contract.command.BridgeAckCommandsRequest
import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.event.PlayerDecisionEvent
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.session.ContractProtocol
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.downgradeV13TablesToVersion
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.entity.PendingChoiceEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PendingCommandEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import io.github.hvtklab.heroai.server.infra.database.migrate12To13Internal
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Targeted regression suite for review findings F1–F8 and decisions D22/D23 (`#81`).
 */
class Review81RegressionTest {
    private val player = HeroId("h_player")
    private val npcA = HeroId("h_a")
    private val npcB = HeroId("h_b")
    private val father = HeroId("h_father")

    private fun dateOf(gameDay: Int): GameDate = GameDate(195, 1 + (gameDay / 30), 1 + (gameDay % 30))

    @Test
    fun f1_1_f1_2_f1_4_migrationSweepLineSplitsIntervalsAndRewindsCleanly() = runTest {
        for (cutoff in listOf(9, 10, 19, 20, 25, 30)) {
            val dir = Files.createTempDirectory("f1-sweep-$cutoff").toFile()
            val dbPath = dir.resolve("memory.db").absolutePath
            val db = openHeroAiDatabase(dbPath)
            try {
                db.campaignDao().findByKey("init")
                db.close()
                BundledSQLiteDriver().open(dbPath).use { conn ->
                    downgradeV13TablesToVersion(conn, 12)
                    conn.prepare(
                        "INSERT INTO special_relations (id, campaign_key, owner_id, partner_id, role, status, source, started_day, ended_day, is_reverted) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    ).use { stmt ->
                        // SWORN day 10, BELOVED day 20, SPOUSE day 30 — all ACTIVE, mixed direction.
                        listOf(
                            Triple(1L, "SWORN_BOND", 10),
                            Triple(2L, "BELOVED", 20),
                            Triple(3L, "SPOUSE", 30),
                        ).forEach { (id, role, start) ->
                            val (owner, partner) = if (id == 2L) npcB.value to npcA.value else npcA.value to npcB.value
                            stmt.bindLong(1, id)
                            stmt.bindText(2, "c1")
                            stmt.bindText(3, owner)
                            stmt.bindText(4, partner)
                            stmt.bindText(5, role)
                            stmt.bindText(6, "ACTIVE")
                            stmt.bindText(7, "NATIVE")
                            stmt.bindLong(8, start.toLong())
                            stmt.bindNull(9)
                            stmt.bindLong(10, 0L)
                            stmt.step()
                            stmt.reset()
                        }
                    }
                    // Ambiguous kinship intent pointing at SWORN row 1 on day 25 (after BELOVED superseded it).
                    conn.prepare(
                        "INSERT INTO pending_commands (command_id, campaign_key, game_day, payload_json, acked, is_reverted) VALUES (?, ?, ?, ?, 0, 0)",
                    ).use { stmt ->
                        stmt.bindText(1, "cmd-ambig")
                        stmt.bindText(2, "c1")
                        stmt.bindLong(3, 25L)
                        stmt.bindText(4, """{"type":"revoke_relation","commandId":"cmd-ambig","pair":{"heroA":"h_a","heroB":"h_b"},"relation":"SWORN_BOND","_kinship":{"role":"SWORN_BOND","rowIds":[1],"stageA":"NONE","stageB":"NONE","direct":true}}""")
                        stmt.step()
                    }
                    migrate12To13Internal(conn)
                }
                val migratedDb = openHeroAiDatabase(dbPath)
                try {
                    // Before rewind: [10,20) SWORN, [20,30) BELOVED, [30,inf) SPOUSE.
                    val migrated = migratedDb.socialBondDao().findAllByCampaign("c1")
                    assertEquals(3, migrated.size)
                    assertEquals(BondType.SWORN_BOND, migrated[0].bondType)
                    assertEquals(10, migrated[0].startedDay)
                    assertEquals(20, migrated[0].endedDay)
                    assertEquals(SocialBondEndReason.SUPERSEDED, migrated[0].endReason)
                    assertEquals(BondType.BELOVED, migrated[1].bondType)
                    assertEquals(20, migrated[1].startedDay)
                    assertEquals(30, migrated[1].endedDay)
                    assertEquals(SocialBondEndReason.SUPERSEDED, migrated[1].endReason)
                    assertEquals(BondType.SPOUSE, migrated[2].bondType)
                    assertEquals(30, migrated[2].startedDay)
                    assertNull(migrated[2].endedDay)
                    assertEquals(SocialBondStatus.ACTIVE, migrated[2].status)

                    // Rewind to cutoff and check exactly one ACTIVE (or empty at day 9).
                    migratedDb.socialBondDao().rewindTo("c1", cutoff)
                    val active = migratedDb.socialBondDao().findActiveByCampaign("c1")
                    val expected = when (cutoff) {
                        9 -> emptyList()
                        10, 19 -> listOf(BondType.SWORN_BOND)
                        20, 25 -> listOf(BondType.BELOVED)
                        30 -> listOf(BondType.SPOUSE)
                        else -> error("unexpected")
                    }
                    assertEquals(expected, active.map { it.bondType }, "cutoff=$cutoff")
                    assertEquals(0, migratedDb.socialBondDao().countDuplicateActivePairs("c1"))
                    // Rewind must never reopen an invalidated ambiguous intent.
                    assertTrue(migratedDb.pendingCommandDao().findUnacked("c1").isEmpty())
                } finally {
                    migratedDb.close()
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun f1_3_dbRejectsDuplicateActivePairsAndAllowsMultipleEnded() = runTest {
        val dir = Files.createTempDirectory("f1-3-unique").toFile()
        val dbPath = dir.resolve("memory.db").absolutePath
        try {
            val db = openHeroAiDatabase(dbPath)
            try {
                val pair = HeroPair.of(npcA, npcB)
                val id1 = db.socialBondDao().insert(
                    SocialBondEntity(
                        campaignKey = "c1", heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                        bondType = BondType.SWORN_BOND, status = SocialBondStatus.ACTIVE,
                        source = SocialBondSource.NATIVE, startedDay = 10,
                    ),
                )
                // Duplicate ACTIVE must fail at SQLite level.
                assertFails {
                    db.socialBondDao().insert(
                        SocialBondEntity(
                            campaignKey = "c1", heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                            bondType = BondType.BELOVED, status = SocialBondStatus.ACTIVE,
                            source = SocialBondSource.NATIVE, startedDay = 12,
                        ),
                    )
                }
                // Batch insert with duplicate must also fail.
                assertFails {
                    db.socialBondDao().insertAll(
                        listOf(
                            SocialBondEntity(
                                campaignKey = "c2", heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                                bondType = BondType.SWORN_BOND, status = SocialBondStatus.ACTIVE,
                                source = SocialBondSource.NATIVE, startedDay = 10,
                            ),
                            SocialBondEntity(
                                campaignKey = "c2", heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                                bondType = BondType.SPOUSE, status = SocialBondStatus.ACTIVE,
                                source = SocialBondSource.NATIVE, startedDay = 11,
                            ),
                        ),
                    )
                }
                // Multiple ENDED rows are allowed; closing and reopening on the same day works.
                db.socialBondDao().replacePairEpisode(
                    endingId = id1,
                    endReason = SocialBondEndReason.SUPERSEDED,
                    day = 15,
                    replacement = SocialBondEntity(
                        campaignKey = "c1", heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                        bondType = BondType.BELOVED, status = SocialBondStatus.ACTIVE,
                        source = SocialBondSource.NATIVE, startedDay = 15,
                    ),
                )
                assertEquals(1, db.socialBondDao().findActiveByCampaign("c1").size)
                assertEquals(0, db.socialBondDao().countDuplicateActivePairs("c1"))
            } finally {
                db.close()
            }
            // Reopening DB must pass Room schema validation cleanly and preserve the row.
            val reopened = openHeroAiDatabase(dbPath)
            try {
                assertEquals(1, reopened.socialBondDao().findActiveByCampaign("c1").size)
            } finally {
                reopened.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun f2_1_revokedKinshipBondIsNotResurrectedWhenNextTickHasNullBonds() = runTest {
        val dir = Files.createTempDirectory("f2-1-resurrect").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), transactionRunner = tx, pendingChoiceDao = db.pendingChoiceDao(),
                bridgeSessionDao = db.bridgeSessionDao(), bondEvidenceDao = db.bondEvidenceDao(),
                socialBondDao = db.socialBondDao(), familyEvidenceDao = db.familyEvidenceDao(),
            )
            val ingestion = EventIngestionService(
                campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), battleBondProcessor = BattleBondProcessor(),
                dailySocialProcessor = DailySocialProcessor(), monthlyDecayProcessor = MonthlyDecayProcessor(),
                transactionRunner = tx, pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
                bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(), familyEvidenceDao = db.familyEvidenceDao(),
            )
            val queue = CommandQueueService(
                socialBonds = db.socialBondDao(), relationships = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), transactionRunner = tx,
                bridgeSessionDao = db.bridgeSessionDao(), campaignDao = db.campaignDao(),
            )

            val d1 = GameDate(195, 1, 1)
            val d2 = GameDate(195, 1, 2)
            val key = session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("S1"), "P", 170),
                    currentDate = d1, playerHero = HeroRef(player, "P"), sessionEpoch = 1L,
                ),
            ).campaignKey

            // Day 1: Half-siblings (same father) with SWORN_BOND.
            val tick1 = DayTickEvent(
                date = d1,
                repairSnapshotId = "snap-1",
                heroes = listOf(
                    HeroSnapshot(player, "P"),
                    HeroSnapshot(
                        npcA, "A",
                        nativeSocial = NativeSocialSnapshot(
                            bonds = NativeBondSnapshot(sworn = setOf(npcB), romance = emptyMap(), spouse = emptySet()),
                            liveFamily = NativeFamilySnapshot(fathers = setOf(father), mothers = emptySet(), children = emptySet(), siblings = emptyMap()),
                        ),
                    ),
                    HeroSnapshot(
                        npcB, "B",
                        nativeSocial = NativeSocialSnapshot(
                            bonds = NativeBondSnapshot(sworn = setOf(npcA), romance = emptyMap(), spouse = emptySet()),
                            liveFamily = NativeFamilySnapshot(fathers = setOf(father), mothers = emptySet(), children = emptySet(), siblings = emptyMap()),
                        ),
                    ),
                ),
            )
            ingestion.ingest(BridgeSendEventsRequest(campaignKey = key, events = listOf(tick1), sessionEpoch = 1L, batchSequence = 1L))
            val polled = queue.poll(key, 1L).commands.filterIsInstance<RevokeRelationCommand>()
            assertEquals(1, polled.size)
            val cmd = polled.single()

            queue.ack(
                BridgeAckCommandsRequest(
                    campaignKey = key,
                    sessionEpoch = 1L,
                    appliedGameDay = d1.gameDay,
                    commandIds = listOf(cmd.commandId),
                    repairResults = listOf(
                        BondRepairResult(
                            commandId = cmd.commandId,
                            pair = cmd.pair,
                            status = BondRepairStatus.APPLIED,
                        ),
                    ),
                ),
            )

            // Day 2: both heroes report bonds = null (unavailable). Retained edge MUST NOT resurrect oath!
            val tick2 = DayTickEvent(
                date = d2,
                heroes = listOf(
                    HeroSnapshot(player, "P"),
                    HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = null)),
                    HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = null)),
                ),
            )
            ingestion.ingest(BridgeSendEventsRequest(campaignKey = key, events = listOf(tick2), sessionEpoch = 1L, batchSequence = 2L))

            val rows = db.socialBondDao().findAllByCampaign(key.value)
            assertEquals(1, rows.size)
            assertEquals(SocialBondStatus.ENDED, rows.single().status)
            assertEquals(SocialBondEndReason.REVOKED_KINSHIP, rows.single().endReason)
            assertTrue(queue.poll(key, 1L).commands.filterIsInstance<RevokeRelationCommand>().isEmpty())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun f3_1_f3_2_absentOwnerStaleEmptyNeverCausesDivorced() = runTest {
        val dir = Files.createTempDirectory("f3-stale-empty").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), transactionRunner = tx, bridgeSessionDao = db.bridgeSessionDao(),
                bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(),
            )
            val ingestion = EventIngestionService(
                campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), battleBondProcessor = BattleBondProcessor(),
                dailySocialProcessor = DailySocialProcessor(), monthlyDecayProcessor = MonthlyDecayProcessor(),
                transactionRunner = tx, bridgeSessionDao = db.bridgeSessionDao(),
                bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(),
            )
            val key = session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("S1"), "P", 170),
                    currentDate = GameDate(195, 1, 2), playerHero = HeroRef(player, "P"), sessionEpoch = 1L,
                ),
            ).campaignKey

            // Day 2: A reports SWORN with B, B reports EMPTY.
            ingestion.ingest(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(195, 1, 2),
                            heroes = listOf(
                                HeroSnapshot(player, "P"),
                                HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(npcB), romance = emptyMap(), spouse = emptySet()))),
                                HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = emptySet()))),
                            ),
                        ),
                    ),
                ),
            )
            assertEquals(1, db.socialBondDao().findActiveByCampaign(key.value).size)

            // Day 3: A reports EMPTY, B absent from roster -> MUST stay ACTIVE, no DIVORCED, no memory.
            ingestion.ingest(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(195, 1, 3),
                            heroes = listOf(
                                HeroSnapshot(player, "P"),
                                HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = emptySet()))),
                            ),
                        ),
                    ),
                ),
            )
            assertEquals(1, db.socialBondDao().findActiveByCampaign(key.value).size)
            assertTrue(db.memoryDao().findActiveByCampaign(key.value).isEmpty())

            // Day 4: Both present and EMPTY -> closes once with DIVORCED and 1 memory.
            ingestion.ingest(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 3L,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(195, 1, 4),
                            heroes = listOf(
                                HeroSnapshot(player, "P"),
                                HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = emptySet()))),
                                HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = emptySet()))),
                            ),
                        ),
                    ),
                ),
            )
            val ended = db.socialBondDao().findAllByCampaign(key.value).single()
            assertEquals(SocialBondStatus.ENDED, ended.status)
            assertEquals(SocialBondEndReason.DIVORCED, ended.endReason)
            assertEquals(1, db.memoryDao().findActiveByCampaign(key.value).size)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun f4_1_f4_2_partialSwornReadNeverDowngradesBelovedOrUnverifiedSpouse() {
        val pair = HeroPair.of(npcA, npcB)
        val heroes = listOf(
            HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(npcB), romance = null, spouse = null))),
            HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(npcA), romance = null, spouse = null))),
        )
        // ACTIVE BELOVED must survive when only SWORN is readable.
        val beloved = listOf(
            SocialBondEntity(
                id = 1L, campaignKey = "c1", heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                bondType = BondType.BELOVED, status = SocialBondStatus.ACTIVE, source = SocialBondSource.NATIVE, startedDay = 10,
            ),
        )
        assertTrue(
            SocialBondReconciler.reconcile("c1", player, 20, heroes, beloved, emptyList(), emptyList(), useCurrentTickObservations = true).isEmpty,
        )
        // UNVERIFIED SPOUSE must survive when only SWORN is readable.
        val unverifiedSpouse = listOf(
            SocialBondEntity(
                id = 2L, campaignKey = "c1", heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                bondType = BondType.SPOUSE, status = SocialBondStatus.UNVERIFIED, source = SocialBondSource.LEGACY, startedDay = 10,
            ),
        )
        assertTrue(
            SocialBondReconciler.reconcile("c1", player, 20, heroes, unverifiedSpouse, emptyList(), emptyList(), useCurrentTickObservations = true).isEmpty,
        )
        // F4.2: When both sides confirm BELOVED & SPOUSE empty while SWORN is present, downgrade succeeds once.
        val confirmedHeroes = listOf(
            HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(npcB), romance = emptyMap(), spouse = emptySet()))),
            HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(npcA), romance = emptyMap(), spouse = emptySet()))),
        )
        val downgraded = SocialBondReconciler.reconcile("c1", player, 21, confirmedHeroes, beloved, emptyList(), emptyList(), useCurrentTickObservations = true)
        assertEquals(listOf(1L), downgraded.endings.map { it.id })
        assertEquals(BondType.SWORN_BOND, downgraded.inserts.single().bondType)
    }

    @Test
    fun f5_1_replyAgainstUnverifiedSpouseIsDeferredWithoutSideEffects() = runTest {
        val dir = Files.createTempDirectory("f5-1-reply").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), transactionRunner = tx, pendingChoiceDao = db.pendingChoiceDao(),
                bridgeSessionDao = db.bridgeSessionDao(), socialBondDao = db.socialBondDao(),
            )
            val ingestion = EventIngestionService(
                campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), battleBondProcessor = BattleBondProcessor(),
                dailySocialProcessor = DailySocialProcessor(), monthlyDecayProcessor = MonthlyDecayProcessor(),
                transactionRunner = tx, pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
                socialBondDao = db.socialBondDao(),
            )
            val key = session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("S1"), "P", 170),
                    currentDate = GameDate(195, 1, 10), playerHero = HeroRef(player, "P"), sessionEpoch = 1L,
                ),
            ).campaignKey

            val pair = HeroPair.of(player, npcA)
            db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = key.value, heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                    bondType = BondType.SPOUSE, status = SocialBondStatus.UNVERIFIED,
                    source = SocialBondSource.LEGACY, startedDay = 5,
                ),
            )
            val choice = PendingChoiceContext.Proposal(
                commandId = CommandId("cmd-prop-1"),
                npcId = npcA,
                npcName = "A",
                kind = ProposalKind.SWORN,
                effectivePoints = 900,
                totalCompat = 80,
                cityId = null,
            )
            db.pendingChoiceDao().upsertAll(
                listOf(PendingChoiceEntity(key.value, "cmd-prop-1", 10, ContractJson.encodeToString<PendingChoiceContext>(choice))),
            )

            // Accept (choiceIndex = 0) MUST be deferred without ending UNVERIFIED SPOUSE or emitting SetRelationCommand.
            ingestion.ingest(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(PlayerDecisionEvent(CommandId("cmd-prop-1"), 0, GameDate(195, 1, 11))),
                ),
            )
            val row = db.socialBondDao().findAllByCampaign(key.value).single()
            assertEquals(BondType.SPOUSE, row.bondType)
            assertEquals(SocialBondStatus.UNVERIFIED, row.status)
            assertTrue(db.pendingCommandDao().findUnacked(key.value).isEmpty())
            assertTrue(db.memoryDao().findActiveByCampaign(key.value).isEmpty())
            assertNotNull(db.pendingChoiceDao().findUnresolvedByCommandId(key.value, "cmd-prop-1"))

            // Direct planSimulationBond guard also blocks overwriting UNVERIFIED.
            val blocked = SocialBondReconciler.planSimulationBond(key.value, pair, BondType.SWORN_BOND, 11, listOf(row))
            assertTrue(blocked.blocked)
            assertTrue(blocked.isEmpty)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun f6_1_emptyRosterMonthlyDecayProtectsSpouse() = runTest {
        val dir = Files.createTempDirectory("f6-1-decay").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), transactionRunner = tx, bridgeSessionDao = db.bridgeSessionDao(),
                socialBondDao = db.socialBondDao(),
            )
            val ingestion = EventIngestionService(
                campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), battleBondProcessor = BattleBondProcessor(),
                dailySocialProcessor = DailySocialProcessor(), monthlyDecayProcessor = MonthlyDecayProcessor(),
                transactionRunner = tx, bridgeSessionDao = db.bridgeSessionDao(), socialBondDao = db.socialBondDao(),
            )
            val start = GameDate(195, 1, 1)
            val key = session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("S1"), "P", 170),
                    currentDate = start, playerHero = HeroRef(player, "P"), sessionEpoch = 1L,
                ),
            ).campaignKey

            val pair = HeroPair.of(player, npcA)
            db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = key.value, heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                    bondType = BondType.SPOUSE, status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.NATIVE, startedDay = 100,
                ),
            )
            db.relationshipDao().upsert(
                RelationshipEntity(
                    campaignKey = key.value, heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                    gameDay = start.gameDay - 1000,
                    favor = 1000, respect = 0, gratitude = 0, approval = 0,
                    favorBToA = 1000, respectBToA = 0, gratitudeBToA = 0, approvalBToA = 0,
                    battleCompat = 0, socialCompat = 0,
                    stageAToB = RelationStage.COUPLE, stageBToA = RelationStage.COUPLE,
                    lastInteractionDay = start.gameDay - 1000, cooldownUntilMonthIndex = 0, isReverted = false,
                ),
            )

            // Next month with empty heroes list -> spouse MUST keep favor=1000 and emit no AdjustRelationMetrics(-4).
            ingestion.ingest(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(DayTickEvent(date = GameDate(195, 2, 1), heroes = emptyList())),
                ),
            )
            val rel = db.relationshipDao().findActivePair(key.value, pair.heroA.value, pair.heroB.value)!!
            assertEquals(1000, rel.favor)
            assertEquals(1000, rel.favorBToA)
            assertTrue(
                db.pendingCommandDao().findUnacked(key.value)
                    .mapNotNull { decodeStoredCommand(it.payloadJson) as? AdjustRelationMetricsCommand }
                    .isEmpty(),
            )
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun f7_1_f7_3_unclassifiedRomancePreservesBelovedAndNeverInventsLover() {
        val pair = HeroPair.of(npcA, npcB)
        val heroes = listOf(
            HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(romance = emptyMap(), spouse = emptySet(), unclassifiedRomance = setOf(npcB)))),
            HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(romance = emptyMap(), spouse = emptySet(), unclassifiedRomance = setOf(npcA)))),
        )
        // F7.1: Existing BELOVED stays BELOVED (no LOVER, no DIVORCED).
        val beloved = listOf(
            SocialBondEntity(
                id = 1L, campaignKey = "c1", heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                bondType = BondType.BELOVED, status = SocialBondStatus.ACTIVE,
                source = SocialBondSource.SIMULATION, startedDay = 10,
            ),
        )
        val diffExisting = SocialBondReconciler.reconcile("c1", player, 12, heroes, beloved, emptyList(), emptyList(), useCurrentTickObservations = true)
        assertTrue(diffExisting.isEmpty)

        // F7.3: No prior history -> never fabricates LOVER.
        val diffNone = SocialBondReconciler.reconcile("c1", player, 12, heroes, emptyList(), emptyList(), emptyList(), useCurrentTickObservations = true)
        assertTrue(diffNone.isEmpty)
    }

    @Test
    fun f8_1_f8_2_f8_3_simulationBondEndsOnlyAfterNativeConfirmationAndRewindClearsProof() = runTest {
        val dir = Files.createTempDirectory("f8-d23").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val pair = HeroPair.of(npcA, npcB)
            val id = db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = "c1", heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                    bondType = BondType.SWORN_BOND, status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.SIMULATION, startedDay = 10, nativeConfirmedGameDay = null,
                ),
            )
            val emptyBoth = listOf(
                HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = emptySet()))),
                HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = emptySet()))),
            )
            // F8.2: Before native confirmation, bilateral EMPTY keeps SIMULATION bond ACTIVE.
            val beforeConfirm = SocialBondReconciler.reconcile(
                "c1", player, 11, emptyBoth, db.socialBondDao().findAllByCampaign("c1"),
                emptyList(), emptyList(), useCurrentTickObservations = true,
            )
            assertTrue(beforeConfirm.isEmpty)

            // Day 12: Native confirms exact SWORN_BOND -> records nativeConfirmedGameDay = 12, source stays SIMULATION.
            val presentBoth = listOf(
                HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(npcB), romance = emptyMap(), spouse = emptySet()))),
                HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(npcA), romance = emptyMap(), spouse = emptySet()))),
            )
            val confirmDiff = SocialBondReconciler.reconcile(
                "c1", player, 12, presentBoth, db.socialBondDao().findAllByCampaign("c1"),
                emptyList(), emptyList(), useCurrentTickObservations = true,
            )
            assertEquals(listOf(SocialBondConfirmation(id, 12)), confirmDiff.confirmations)
            db.socialBondDao().markNativeConfirmed(id, 12)
            assertEquals(12, db.socialBondDao().findAllByCampaign("c1").single().nativeConfirmedGameDay)
            assertEquals(SocialBondSource.SIMULATION, db.socialBondDao().findAllByCampaign("c1").single().source)

            // F8.1: Day 13 bilateral EMPTY now closes episode once with DIVORCED.
            val endDiff = SocialBondReconciler.reconcile(
                "c1", player, 13, emptyBoth, db.socialBondDao().findAllByCampaign("c1"),
                emptyList(), emptyList(), useCurrentTickObservations = true,
            )
            assertEquals(listOf(id), endDiff.endings.map { it.id })
            assertEquals(SocialBondEndReason.DIVORCED, endDiff.endings.single().endReason)

            // F8.3: Rewind to day 11 clears confirmation day -> EMPTY is protected again.
            db.socialBondDao().rewindTo("c1", 11)
            assertNull(db.socialBondDao().findAllByCampaign("c1").single().nativeConfirmedGameDay)
            assertTrue(
                SocialBondReconciler.reconcile(
                    "c1", player, 12, emptyBoth, db.socialBondDao().findAllByCampaign("c1"),
                    emptyList(), emptyList(), useCurrentTickObservations = true,
                ).isEmpty,
            )
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }
}
