package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.contract.command.SetRelationCommand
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
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerMetrics
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerRelationship
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationLevel
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MilestoneEligibility
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceType
import io.github.hvtklab.heroai.server.domain.social.model.EvidenceCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.entity.PendingChoiceEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Targeted regression suite for re-review findings R1–R4 (`#81`, D22/D23).
 */
class Review81R1ToR4RegressionTest {
    private val player = HeroId("h_player")
    private val npcA = HeroId("h_a")
    private val npcB = HeroId("h_b")
    private val npcC = HeroId("h_c")
    private val father = HeroId("h_father")

    private fun uSnapshot(target: HeroId): NativeBondSnapshot = NativeBondSnapshot(
        sworn = emptySet(),
        romance = emptyMap(),
        spouse = emptySet(),
        unclassifiedRomance = setOf(target),
    )

    private fun loverSnapshot(target: HeroId): NativeBondSnapshot = NativeBondSnapshot(
        sworn = emptySet(),
        romance = mapOf(target to BondType.LOVER),
        spouse = emptySet(),
    )

    @Test
    fun r1_1_r1_2_r1_3_unclassifiedRomanceRecordsPresentEvidenceBlocksSwornAndSurvivesRewind() = runTest {
        val dir = Files.createTempDirectory("r1-unclassified").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val heroA = HeroSnapshot(
                npcA, "A",
                nativeSocial = NativeSocialSnapshot(
                    bonds = NativeBondSnapshot(
                        sworn = emptySet(),
                        romance = mapOf(npcC to BondType.BELOVED),
                        spouse = emptySet(),
                        unclassifiedRomance = setOf(npcB),
                    ),
                ),
            )
            val heroB = HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = uSnapshot(npcA)))
            // R1.1: isNativeLover returns true for unclassifiedRomance (blocks SWORN).
            assertTrue(MilestoneEligibility.isNativeLover(heroA, heroB, player))
            assertFalse(MilestoneEligibility.isNativeLover(heroB, HeroSnapshot(npcC, "C"), player))

            // R1.1 & R1.2: Recorder stores PRESENT coverage and directed ROMANCE_UNCLASSIFIED + BELOVED edges.
            val d10 = GameDate(195, 1, 10)
            db.bondEvidenceDao().recordBondEvidence("c1", DayTickEvent(date = d10, heroes = listOf(heroA, heroB)))
            val snap10 = db.bondEvidenceDao().snapshotAt("c1", d10.gameDay)
            assertEquals(
                EvidenceCoverageStatus.PRESENT,
                snap10.coverage.single { it.ownerId == npcA.value && it.slot == BondEvidenceSlot.ROMANCE }.status,
            )
            assertEquals(
                EvidenceCoverageStatus.PRESENT,
                snap10.coverage.single { it.ownerId == npcB.value && it.slot == BondEvidenceSlot.ROMANCE }.status,
            )
            assertTrue(snap10.edges.any { it.ownerId == npcA.value && it.targetId == npcB.value && it.bondType == BondEvidenceType.ROMANCE_UNCLASSIFIED })
            assertTrue(snap10.edges.any { it.ownerId == npcA.value && it.targetId == npcC.value && it.bondType == BondEvidenceType.BELOVED })
            assertTrue(snap10.edges.any { it.ownerId == npcB.value && it.targetId == npcA.value && it.bondType == BondEvidenceType.ROMANCE_UNCLASSIFIED })

            // R1.2: Next tick with bonds = null preserves edges; true EMPTY closes them.
            val d11 = GameDate(195, 1, 11)
            db.bondEvidenceDao().recordBondEvidence(
                "c1",
                DayTickEvent(
                    date = d11,
                    heroes = listOf(
                        HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = null)),
                        HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = null)),
                    ),
                ),
            )
            assertEquals(3, db.bondEvidenceDao().findActiveEdgesByCampaign("c1").size)

            // R1.3: U -> BELOVED -> U same day and rewind; U never confirms SIMULATION D23.
            val pair = HeroPair.of(npcA, npcB)
            val simId = db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = "c1", heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                    bondType = BondType.BELOVED, status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.SIMULATION, startedDay = d10.gameDay,
                ),
            )
            val diffU = SocialBondReconciler.reconcile(
                "c1", player, d11.gameDay,
                listOf(
                    HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = uSnapshot(npcB))),
                    HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = uSnapshot(npcA))),
                ),
                db.socialBondDao().findAllByCampaign("c1"),
                emptyList(), emptyList(), useCurrentTickObservations = true,
            )
            assertTrue(diffU.isEmpty)
            assertNull(db.socialBondDao().findAllByCampaign("c1").single { it.id == simId }.nativeConfirmedGameDay)

            // True EMPTY on day 12 closes ROMANCE edges.
            val d12 = GameDate(195, 1, 12)
            db.bondEvidenceDao().recordBondEvidence(
                "c1",
                DayTickEvent(
                    date = d12,
                    heroes = listOf(
                        HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(emptySet(), emptyMap(), emptySet()))),
                        HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(emptySet(), emptyMap(), emptySet()))),
                    ),
                ),
            )
            assertTrue(db.bondEvidenceDao().findActiveEdgesByCampaign("c1").isEmpty())
            db.bondEvidenceDao().markRevertedAfter("c1", d11.gameDay)
            assertEquals(3, db.bondEvidenceDao().findEdgesAt("c1", d11.gameDay).size)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun r1_4_unclassifiedRomanceProtectsHostileCleanupAndDefersConflictingReply() = runTest {
        val dir = Files.createTempDirectory("r1-4-guards").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), transactionRunner = tx, pendingChoiceDao = db.pendingChoiceDao(),
                bridgeSessionDao = db.bridgeSessionDao(), bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(),
            )
            val ingestion = EventIngestionService(
                campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), battleBondProcessor = BattleBondProcessor(),
                dailySocialProcessor = DailySocialProcessor(), monthlyDecayProcessor = MonthlyDecayProcessor(),
                transactionRunner = tx, pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
                bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(),
            )
            val d1 = GameDate(195, 1, 1)
            val key = session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("S1"), "P", 170),
                    currentDate = d1, playerHero = HeroRef(player, "P"), sessionEpoch = 1L,
                ),
            ).campaignKey

            // Record unclassified romance between player and npcA.
            ingestion.ingest(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = d1,
                            heroes = listOf(
                                HeroSnapshot(player, "P", nativeSocial = NativeSocialSnapshot(bonds = uSnapshot(npcA))),
                                HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = uSnapshot(player))),
                            ),
                        ),
                    ),
                ),
            )
            // Pending SWORN proposal reply must be deferred without emitting SetRelationCommand.
            val choice = PendingChoiceContext.Proposal(
                commandId = CommandId("cmd-sworn-u"),
                kind = ProposalKind.SWORN,
                npcId = npcA,
                npcName = "A",
                effectivePoints = 1000,
                totalCompat = 90,
            )
            db.pendingChoiceDao().upsertAll(
                listOf(PendingChoiceEntity(key.value, "cmd-sworn-u", d1.gameDay, ContractJson.encodeToString<PendingChoiceContext>(choice))),
            )
            ingestion.ingest(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(PlayerDecisionEvent(CommandId("cmd-sworn-u"), 0, GameDate(195, 1, 2))),
                ),
            )
            assertNotNull(db.pendingChoiceDao().findUnresolvedByCommandId(key.value, "cmd-sworn-u"))
            assertTrue(
                db.pendingCommandDao().findUnacked(key.value)
                    .mapNotNull { decodeStoredCommand(it.payloadJson) as? SetRelationCommand }
                    .isEmpty(),
            )
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun r2_1_r2_2_kinshipReconcilerDefersUnclassifiedRomanceInsteadOfFalseLocalClosure() = runTest {
        for (bondType in listOf(BondType.BELOVED, BondType.LOVER)) {
            val dir = Files.createTempDirectory("r2-kinship-${bondType.name}").toFile()
            val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
            try {
                val tx = RoomTransactionRunner(db)
                val session = SessionService(
                    campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                    pendingCommandDao = db.pendingCommandDao(), transactionRunner = tx, bridgeSessionDao = db.bridgeSessionDao(),
                    bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(), familyEvidenceDao = db.familyEvidenceDao(),
                )
                val ingestion = EventIngestionService(
                    campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                    pendingCommandDao = db.pendingCommandDao(), battleBondProcessor = BattleBondProcessor(),
                    dailySocialProcessor = DailySocialProcessor(), monthlyDecayProcessor = MonthlyDecayProcessor(),
                    transactionRunner = tx, bridgeSessionDao = db.bridgeSessionDao(),
                    bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(), familyEvidenceDao = db.familyEvidenceDao(),
                )
                val d1 = GameDate(195, 1, 1)
                val key = session.syncSession(
                    BridgeSyncSessionRequest(
                        schemaVersion = ContractProtocol.VERSION,
                        campaign = CampaignRef(player, ScenarioId("S1"), "P", 170),
                        currentDate = d1, playerHero = HeroRef(player, "P"), sessionEpoch = 1L,
                    ),
                ).campaignKey

                val pair = HeroPair.of(npcA, npcB)
                val epId = db.socialBondDao().insert(
                    SocialBondEntity(
                        campaignKey = key.value, heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                        bondType = bondType, status = SocialBondStatus.ACTIVE,
                        source = SocialBondSource.NATIVE, startedDay = d1.gameDay - 5,
                    ),
                )

                // R2.1: Half-siblings with empty live children both sides + U two-way -> MUST stay ACTIVE, no command, no REVOKED_KINSHIP.
                val famA = NativeFamilySnapshot(fathers = setOf(father), mothers = emptySet(), children = emptySet(), siblings = emptyMap())
                val famB = NativeFamilySnapshot(fathers = setOf(father), mothers = emptySet(), children = emptySet(), siblings = emptyMap())
                ingestion.ingest(
                    BridgeSendEventsRequest(
                        campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                        events = listOf(
                            DayTickEvent(
                                date = d1,
                                repairSnapshotId = "snap-r2",
                                heroes = listOf(
                                    HeroSnapshot(player, "P"),
                                    HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = uSnapshot(npcB), liveFamily = famA)),
                                    HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = uSnapshot(npcA), liveFamily = famB)),
                                ),
                            ),
                        ),
                    ),
                )
                val row = db.socialBondDao().findAllByCampaign(key.value).single()
                assertEquals(epId, row.id)
                assertEquals(SocialBondStatus.ACTIVE, row.status)
                assertNull(row.endReason)
                assertTrue(
                    db.pendingCommandDao().findUnacked(key.value)
                        .mapNotNull { decodeStoredCommand(it.payloadJson) as? RevokeRelationCommand }
                        .isEmpty(),
                )
                assertTrue(db.memoryDao().findActiveByCampaign(key.value).isEmpty())

                // R2.2: One-sided U + other EMPTY still defers.
                ingestion.ingest(
                    BridgeSendEventsRequest(
                        campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                        events = listOf(
                            DayTickEvent(
                                date = GameDate(195, 1, 2),
                                repairSnapshotId = "snap-r2-2",
                                heroes = listOf(
                                    HeroSnapshot(player, "P"),
                                    HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = uSnapshot(npcB), liveFamily = famA)),
                                    HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(emptySet(), emptyMap(), emptySet()), liveFamily = famB)),
                                ),
                            ),
                        ),
                    ),
                )
                assertEquals(SocialBondStatus.ACTIVE, db.socialBondDao().findAllByCampaign(key.value).single().status)
            } finally {
                db.close()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun r3_1_r3_2_r3_3_r3_4_explicitBilateralSubtypeTransitionBelovedToLoverAndRewind() = runTest {
        val dir = Files.createTempDirectory("r3-subtype").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val pairNpc = HeroPair.of(npcA, npcB)
            val epNpc = db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = "c1", heroAId = pairNpc.heroA.value, heroBId = pairNpc.heroB.value,
                    bondType = BondType.BELOVED, status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.NATIVE, startedDay = 10,
                ),
            )

            // R3.3: Disagreeing sides (BELOVED vs LOVER) keep BELOVED and log conflict.
            val disagreeDiff = SocialBondReconciler.reconcile(
                "c1", player, 15,
                listOf(
                    HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(emptySet(), mapOf(npcB to BondType.BELOVED), emptySet()))),
                    HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = loverSnapshot(npcA))),
                ),
                db.socialBondDao().findAllByCampaign("c1"),
                emptyList(), emptyList(), useCurrentTickObservations = true,
            )
            assertTrue(disagreeDiff.isEmpty)
            assertTrue(disagreeDiff.conflictLogs.isNotEmpty())

            // R3.1: Both sides confirm LOVER -> closes BELOVED with SUPERSEDED (no DIVORCED) and opens ACTIVE LOVER.
            val swapDiff = SocialBondReconciler.reconcile(
                "c1", player, 20,
                listOf(
                    HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = loverSnapshot(npcB))),
                    HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = loverSnapshot(npcA))),
                ),
                db.socialBondDao().findAllByCampaign("c1"),
                emptyList(), emptyList(), useCurrentTickObservations = true,
            )
            assertEquals(listOf(epNpc), swapDiff.endings.map { it.id })
            assertEquals(SocialBondEndReason.SUPERSEDED, swapDiff.endings.single().endReason)
            assertEquals(BondType.LOVER, swapDiff.inserts.single().bondType)
            assertTrue(swapDiff.memories.isEmpty())

            db.socialBondDao().markEnded(epNpc, SocialBondEndReason.SUPERSEDED, 20)
            db.socialBondDao().insertAll(swapDiff.inserts)
            assertEquals(listOf(BondType.LOVER), db.socialBondDao().findActiveByCampaign("c1").map { it.bondType })

            // R3.4: Rewind to day 15 restores BELOVED as single ACTIVE.
            db.socialBondDao().rewindTo("c1", 15)
            assertEquals(listOf(BondType.BELOVED), db.socialBondDao().findActiveByCampaign("c1").map { it.bondType })

            // R3.2: Player-NPC bilateral LOVER (with playerRelationship.stage = LOVER) transitions cleanly.
            val pairPlayer = HeroPair.of(player, npcA)
            val epPlayer = db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = "c2", heroAId = pairPlayer.heroA.value, heroBId = pairPlayer.heroB.value,
                    bondType = BondType.BELOVED, status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.NATIVE, startedDay = 10,
                ),
            )
            val playerSwapDiff = SocialBondReconciler.reconcile(
                "c2", player, 20,
                listOf(
                    HeroSnapshot(player, "P", nativeSocial = NativeSocialSnapshot(bonds = loverSnapshot(npcA))),
                    HeroSnapshot(
                        npcA, "A",
                        nativeSocial = NativeSocialSnapshot(
                            bonds = loverSnapshot(player),
                            playerRelationship = NativePlayerRelationship(
                                NativeRelationStage(RelationStage.LOVER),
                                NativeRelationLevel(RelationLevel.BONDED),
                                NativePlayerMetrics(900, 100, 100, 100),
                                1200,
                            ),
                        ),
                    ),
                ),
                db.socialBondDao().findAllByCampaign("c2"),
                emptyList(), emptyList(), useCurrentTickObservations = true,
            )
            assertEquals(listOf(epPlayer), playerSwapDiff.endings.map { it.id })
            assertEquals(SocialBondEndReason.SUPERSEDED, playerSwapDiff.endings.single().endReason)
            assertEquals(BondType.LOVER, playerSwapDiff.inserts.single().bondType)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun r4_1_r4_2_r4_3_r4_4_unclassifiedRomanceDoesNotBlockSwornOrSpouseEnding() = runTest {
        val dir = Files.createTempDirectory("r4-slot-scope").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val pair = HeroPair.of(npcA, npcB)
            val swornId = db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = "c1", heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                    bondType = BondType.SWORN_BOND, status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.NATIVE, startedDay = 10,
                ),
            )
            val heroesU = listOf(
                HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = uSnapshot(npcB))),
                HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = uSnapshot(npcA))),
            )

            // R4.2: One sworn slot null keeps oath ACTIVE.
            val partialSworn = listOf(
                HeroSnapshot(npcA, "A", nativeSocial = NativeSocialSnapshot(bonds = uSnapshot(npcB).copy(sworn = null))),
                HeroSnapshot(npcB, "B", nativeSocial = NativeSocialSnapshot(bonds = uSnapshot(npcA))),
            )
            assertTrue(
                SocialBondReconciler.reconcile(
                    "c1", player, 15, partialSworn, db.socialBondDao().findAllByCampaign("c1"),
                    emptyList(), emptyList(), useCurrentTickObservations = true,
                ).isEmpty,
            )

            // R4.1: Bilateral empty sworn + U two-way closes SWORN_BOND with SUPERSEDED (no DIVORCED, no fake LOVER).
            val endSworn = SocialBondReconciler.reconcile(
                "c1", player, 20, heroesU, db.socialBondDao().findAllByCampaign("c1"),
                emptyList(), emptyList(), useCurrentTickObservations = true,
            )
            assertEquals(listOf(swornId), endSworn.endings.map { it.id })
            assertEquals(SocialBondEndReason.SUPERSEDED, endSworn.endings.single().endReason)
            assertTrue(endSworn.inserts.isEmpty())
            assertTrue(endSworn.memories.isEmpty())

            // R4.4: Persist ending and rewind to day 15 -> SWORN_BOND restored ACTIVE.
            db.socialBondDao().markEnded(swornId, SocialBondEndReason.SUPERSEDED, 20)
            assertTrue(db.socialBondDao().findActiveByCampaign("c1").isEmpty())
            db.socialBondDao().rewindTo("c1", 15)
            assertEquals(listOf(BondType.SWORN_BOND), db.socialBondDao().findActiveByCampaign("c1").map { it.bondType })

            // R4.3: SPOUSE with bilateral empty spouse + U closes SPOUSE via DIVORCED (U does not block spouse forever).
            val spouseId = db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = "c2", heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                    bondType = BondType.SPOUSE, status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.NATIVE, startedDay = 10,
                ),
            )
            val endSpouse = SocialBondReconciler.reconcile(
                "c2", player, 25, heroesU, db.socialBondDao().findAllByCampaign("c2"),
                emptyList(), emptyList(), useCurrentTickObservations = true,
            )
            assertEquals(listOf(spouseId), endSpouse.endings.map { it.id })
            assertEquals(SocialBondEndReason.DIVORCED, endSpouse.endings.single().endReason)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }
}
