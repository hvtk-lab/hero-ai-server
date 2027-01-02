package io.github.hvtklab.heroai.server.service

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
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.session.ContractProtocol
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.HeroAiDatabase
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Milestone 2 F6 (D20) test-only regression suite (`R01–R04`).
 *
 * Locks directional score preservation and `BEST_FRIEND` ceiling for eligible extended kin
 * after kinship bond repair, separating direct reconciler unit behavior from full seeder + repair pipeline.
 */
class ExtendedKinRepairRegressionTest {
    private val player = HeroId("WJ10001_PLAYER")
    private val caoCao = HeroId(CaoTestData.CAO_CAO_ID)
    private val caoDe = HeroId(CaoTestData.CAO_DE_ID)
    private val caoRen = HeroId(CaoTestData.CAO_REN_ID)
    private val caoSong = HeroId(CaoTestData.CAO_SONG_ID)

    private class Env(private val ownedDir: File?, val db: HeroAiDatabase) : AutoCloseable {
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
        val commands = CommandQueueService(
            db.pendingCommandDao(),
            tx,
            bridgeSessionDao = db.bridgeSessionDao(),
            campaignDao = db.campaignDao(),
            socialBonds = db.socialBondDao(),
            relationships = db.relationshipDao(),
        )
        val overview = SocialOverviewService.fromDatabase(db, session, tx, proofs)
        override fun close() {
            db.close()
            ownedDir?.deleteRecursively()
        }
    }

    private fun openEnv(prefix: String): Env {
        val dir = Files.createTempDirectory(prefix).toFile()
        return Env(dir, openHeroAiDatabase(File(dir, "memory.db").absolutePath))
    }

    private fun caoFamilyEvidence(campaign: String, day: Int = 74569): PreparedFamilyEvidence {
        val edges = listOf(
            FamilyEvidenceEdgeEntity(campaignKey = campaign, ownerId = caoCao.value, targetId = caoSong.value, source = FamilyEvidenceSource.SCENARIO, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
            FamilyEvidenceEdgeEntity(campaignKey = campaign, ownerId = caoDe.value, targetId = caoSong.value, source = FamilyEvidenceSource.SCENARIO, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
            FamilyEvidenceEdgeEntity(campaignKey = campaign, ownerId = caoCao.value, targetId = caoDe.value, source = FamilyEvidenceSource.SCENARIO, slot = FamilyEvidenceSlot.SIBLINGS, role = FamilyEdgeRole.BROTHER, observedDay = 1),
        )
        return PreparedFamilyEvidence.prepare(campaign, day, edges, scenarioId = "S10102", scenarioProfile = CaoTestData.verifiedCaoProfile())
    }

    @Test
    fun r01_guanduSwornCousinsRepairAckAndCleanTickPreserve1100BestFriendWithoutRepeat() = runBlocking {
        openEnv("f6-r01").use { env ->
            val d1 = GameDate(200, 6, 14)
            val d2 = GameDate(200, 6, 15)
            val pair = HeroPair.of(caoCao, caoRen)

            val k = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("S10102"), "Player", 170),
                    currentDate = d1,
                    playerHero = HeroRef(player, "Player"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey

            // Pre-seed +1100 / +1100 on the cousin pair.
            env.db.relationshipDao().upsert(
                RelationshipEntity(
                    campaignKey = k.value,
                    heroAId = pair.heroA.value,
                    heroBId = pair.heroB.value,
                    gameDay = d1.gameDay,
                    favor = 600, respect = 200, gratitude = 200, approval = 100,
                    favorBToA = 600, respectBToA = 200, gratitudeBToA = 200, approvalBToA = 100,
                    battleCompat = 0, socialCompat = 0,
                    stageAToB = RelationStage.BROTHER, stageBToA = RelationStage.BROTHER,
                    lastInteractionDay = d1.gameDay, cooldownUntilMonthIndex = 0, isReverted = false,
                ),
            )

            // Tick 1: sworn bond natively present on both cousins -> repair command queued once.
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = d1,
                            heroes = listOf(
                                HeroSnapshot(player, "Player", gender = HeroGender.MALE),
                                HeroSnapshot(
                                    caoCao, "Cao Cao", gender = HeroGender.MALE,
                                    nativeSocial = NativeSocialSnapshot(
                                        bonds = NativeBondSnapshot(sworn = setOf(caoRen)),
                                        liveFamily = NativeFamilySnapshot(fathers = setOf(caoSong)),
                                    ),
                                ),
                                HeroSnapshot(
                                    caoRen, "Cao Ren", gender = HeroGender.MALE,
                                    nativeSocial = NativeSocialSnapshot(
                                        bonds = NativeBondSnapshot(sworn = setOf(caoCao)),
                                    ),
                                ),
                            ),
                            scenarioProfile = CaoTestData.verifiedCaoProfile(),
                            repairSnapshotId = "snap-1",
                        ),
                    ),
                ),
            )

            val polled = env.commands.poll(k, 1L).commands.filterIsInstance<RevokeRelationCommand>()
            assertEquals(1, polled.size)
            val cmd = polled.single()
            assertEquals(RelationLevel.BEST_FRIEND, cmd.restoredLevelAToB)
            assertEquals(RelationLevel.BEST_FRIEND, cmd.restoredLevelBToA)

            // Bridge verifies repair APPLIED and ACKs.
            env.commands.ack(
                BridgeAckCommandsRequest(
                    campaignKey = k,
                    sessionEpoch = 1L,
                    commandIds = listOf(cmd.commandId),
                    appliedGameDay = d1.gameDay,
                    repairResults = listOf(
                        BondRepairResult(
                            commandId = cmd.commandId,
                            pair = pair,
                            status = BondRepairStatus.APPLIED,
                            restoredLevelAToB = RelationLevel.BEST_FRIEND,
                            restoredLevelBToA = RelationLevel.BEST_FRIEND,
                        ),
                    ),
                ),
            )

            val episodesAfterAck = env.db.socialBondDao().findByPair(k.value, pair.heroA.value, pair.heroB.value)
            assertTrue(episodesAfterAck.none { !it.isReverted && it.status == SocialBondStatus.ACTIVE })
            assertTrue(episodesAfterAck.any { it.endReason == SocialBondEndReason.REVOKED_KINSHIP })
            assertTrue(episodesAfterAck.none { it.endReason == SocialBondEndReason.DIVORCED })

            val relAfterAck = env.db.relationshipDao().findActivePair(k.value, pair.heroA.value, pair.heroB.value)!!
            assertEquals(1100, relAfterAck.favor + relAfterAck.respect + relAfterAck.gratitude + relAfterAck.approval)
            assertEquals(1100, relAfterAck.favorBToA + relAfterAck.respectBToA + relAfterAck.gratitudeBToA + relAfterAck.approvalBToA)
            assertEquals(RelationStage.BEST_FRIEND, relAfterAck.stageAToB)
            assertEquals(RelationStage.BEST_FRIEND, relAfterAck.stageBToA)

            // Clean tick on next day (no native sworn bond) -> no repeat command and Lookup matches both directions.
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = d2,
                            heroes = listOf(
                                HeroSnapshot(player, "Player", gender = HeroGender.MALE),
                                HeroSnapshot(caoCao, "Cao Cao", gender = HeroGender.MALE, nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot())),
                                HeroSnapshot(caoRen, "Cao Ren", gender = HeroGender.MALE, nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot())),
                            ),
                            scenarioProfile = CaoTestData.verifiedCaoProfile(),
                            repairSnapshotId = "snap-2",
                        ),
                    ),
                ),
            )
            assertTrue(env.commands.poll(k, 1L).commands.filterIsInstance<RevokeRelationCommand>().isEmpty())
            val rowFromA = env.overview.journal(k.value, 1L, caoCao).lookup!!.rows.single { it.partner.heroId == caoRen }
            val rowFromB = env.overview.journal(k.value, 1L, caoRen).lookup!!.rows.single { it.partner.heroId == caoCao }
            assertEquals(RelationLevel.BEST_FRIEND, rowFromA.score!!.relationLevel)
            assertEquals(RelationLevel.BEST_FRIEND, rowFromB.score!!.relationLevel)
        }
    }

    @Test
    fun r01_r04_guanduHongRenReloadKeepsRepairAndRewindAllowsOneNewRepair() = runBlocking {
        val hong = HeroId(CaoTestData.CAO_HONG_ID)
        val pair = HeroPair.of(hong, caoRen)
        val day = GameDate(200, 6, 14)
        val cleanDay = GameDate(200, 6, 15)
        val session = BridgeSyncSessionRequest(
            schemaVersion = ContractProtocol.VERSION,
            campaign = CampaignRef(caoCao, ScenarioId("S10102"), "Cao Cao", 155),
            currentDate = day, playerHero = HeroRef(caoCao, "Cao Cao"), sessionEpoch = 1L,
        )
        fun tick(date: GameDate, sworn: Boolean, snapshot: String): DayTickEvent {
            fun cousin(id: HeroId, name: String, partner: HeroId) = HeroSnapshot(
                id, name, gender = HeroGender.MALE,
                nativeSocial = NativeSocialSnapshot(
                    bonds = NativeBondSnapshot(sworn = if (sworn) setOf(partner) else emptySet()),
                ),
            )
            return DayTickEvent(
                date = date,
                heroes = listOf(
                    HeroSnapshot(caoCao, "Cao Cao", gender = HeroGender.MALE),
                    cousin(hong, "Cao Hong", caoRen),
                    cousin(caoRen, "Cao Ren", hong),
                ),
                scenarioProfile = CaoTestData.verifiedCaoProfile(), repairSnapshotId = snapshot,
            )
        }

        val dir = Files.createTempDirectory("f6-guandu-reload").toFile()
        val path = File(dir, "memory.db").absolutePath
        try {
            val (key, original) = Env(null, openHeroAiDatabase(path)).use { env ->
                val db = env.db
                val k = env.session.syncSession(session).campaignKey
                db.relationshipDao().upsert(
                    RelationshipEntity(
                        campaignKey = k.value, heroAId = hong.value, heroBId = caoRen.value,
                        gameDay = day.gameDay, favor = 1100, favorBToA = 1100,
                        stageAToB = RelationStage.BROTHER, stageBToA = RelationStage.BROTHER,
                        lastInteractionDay = day.gameDay,
                    ),
                )
                env.processor.process(
                    BridgeSendEventsRequest(campaignKey = k, sessionEpoch = 1L, batchSequence = 1L, events = listOf(tick(day, true, "original"))),
                )
                val cmd = env.commands.poll(k, 1L).commands.filterIsInstance<RevokeRelationCommand>().single()
                assertEquals(pair, cmd.pair)
                env.commands.ack(
                    BridgeAckCommandsRequest(
                        campaignKey = k, sessionEpoch = 1L, commandIds = listOf(cmd.commandId),
                        appliedGameDay = day.gameDay,
                        repairResults = listOf(
                            BondRepairResult(
                                commandId = cmd.commandId, pair = pair, status = BondRepairStatus.APPLIED,
                                restoredLevelAToB = RelationLevel.BEST_FRIEND,
                                restoredLevelBToA = RelationLevel.BEST_FRIEND,
                            ),
                        ),
                    ),
                )
                k to cmd.commandId
            }

            // Fresh Room connection and services. No in-memory proof survives reload.
            Env(null, openHeroAiDatabase(path)).use { env ->
                val db = env.db
                val loaded = env.session.syncSession(session.copy(sessionEpoch = 2L))
                assertEquals(key, loaded.campaignKey)
                assertNull(loaded.rewoundFromDay)
                env.processor.process(
                    BridgeSendEventsRequest(campaignKey = key, sessionEpoch = 2L, batchSequence = 1L, events = listOf(tick(cleanDay, false, "clean"))),
                )
                assertTrue(env.commands.poll(key, 2L).commands.none { it is RevokeRelationCommand })
                val episodes = db.socialBondDao().findByPair(key.value, hong.value, caoRen.value)
                assertTrue(episodes.any { !it.isReverted && it.endReason == SocialBondEndReason.REVOKED_KINSHIP })
                assertTrue(episodes.none { !it.isReverted && it.status == SocialBondStatus.ACTIVE })
                for ((from, to) in listOf(hong to caoRen, caoRen to hong)) {
                    val row = env.overview.journal(key.value, 2L, from).lookup!!.rows.single { it.partner.heroId == to }
                    assertEquals(1100, row.score!!.metrics.total)
                    assertEquals(RelationLevel.BEST_FRIEND, row.score!!.relationLevel)
                }

                // Load an older save before the original repair, then observe the oath again.
                val prior = session.copy(currentDate = GameDate(200, 6, 13), sessionEpoch = 3L)
                assertEquals(cleanDay.gameDay, env.session.syncSession(prior).rewoundFromDay)
                assertTrue(env.commands.poll(key, 3L).commands.none { it is RevokeRelationCommand })
                assertTrue(db.socialBondDao().findByPair(key.value, hong.value, caoRen.value).all { it.isReverted })
                val replay = BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 3L, batchSequence = 1L,
                    events = listOf(tick(day, true, "rewound")),
                )
                env.processor.process(replay)
                env.processor.process(replay)
                val fresh = env.commands.poll(key, 3L).commands.filterIsInstance<RevokeRelationCommand>().single()
                assertEquals(pair, fresh.pair)
                assertTrue(fresh.commandId != original)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun r02_directReconcilerInputPreservesComponentMetricsAndAsymmetricBestGoodFriendLevels() {
        val evidence = caoFamilyEvidence("camp-r02")
        val pair = HeroPair.of(caoCao, caoRen)
        val heroes = listOf(
            HeroSnapshot(player, "Player", gender = HeroGender.MALE),
            HeroSnapshot(caoCao, "Cao Cao", gender = HeroGender.MALE, nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(caoRen)))),
            HeroSnapshot(caoRen, "Cao Ren", gender = HeroGender.MALE, nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(caoCao)))),
        )
        val episode = listOf(
            SocialBondEntity(
                id = 10, campaignKey = "camp-r02", heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                bondType = BondType.SWORN_BOND, status = SocialBondStatus.ACTIVE, source = SocialBondSource.NATIVE, startedDay = 1,
            ),
        )

        val metricsHigh = RelationMetrics(favor = 900, respect = 300, gratitude = 200, approval = 100) // 1500
        val metricsMid = RelationMetrics(favor = 450, respect = 150, gratitude = 100, approval = 50) // 750

        // Run 1: 1500 / 750
        val diff1 = KinshipBondReconciler.reconcile(
            playerHeroId = player,
            gameDay = 74569,
            heroes = heroes,
            relationships = mapOf(
                pair to Relationship(
                    pair = pair, bond = BondType.SWORN_BOND,
                    aToB = DirectionalStance(metricsHigh, RelationStage.BROTHER),
                    bToA = DirectionalStance(metricsMid, RelationStage.BROTHER),
                ),
            ),
            activeBondEpisodes = episode,
            familyEvidence = evidence,
            pendingBondPairs = emptySet(),
            nextCommandId = { CommandId("cmd-r02-1") },
        )
        val cmd1 = diff1.commands.single()
        val rel1 = diff1.updatedRelationships.single()
        assertEquals(metricsHigh, rel1.aToB.metrics)
        assertEquals(metricsMid, rel1.bToA.metrics)
        assertEquals(RelationStage.BEST_FRIEND, rel1.aToB.stage)
        assertEquals(RelationStage.GOOD_FRIEND, rel1.bToA.stage)
        assertEquals(RelationLevel.BEST_FRIEND, cmd1.restoredLevelAToB)
        assertEquals(RelationLevel.GOOD_FRIEND, cmd1.restoredLevelBToA)

        // Run 2: reversed 750 / 1500
        val diff2 = KinshipBondReconciler.reconcile(
            playerHeroId = player,
            gameDay = 74569,
            heroes = heroes,
            relationships = mapOf(
                pair to Relationship(
                    pair = pair, bond = BondType.SWORN_BOND,
                    aToB = DirectionalStance(metricsMid, RelationStage.BROTHER),
                    bToA = DirectionalStance(metricsHigh, RelationStage.BROTHER),
                ),
            ),
            activeBondEpisodes = episode,
            familyEvidence = evidence,
            pendingBondPairs = emptySet(),
            nextCommandId = { CommandId("cmd-r02-2") },
        )
        val cmd2 = diff2.commands.single()
        val rel2 = diff2.updatedRelationships.single()
        assertEquals(metricsMid, rel2.aToB.metrics)
        assertEquals(metricsHigh, rel2.bToA.metrics)
        assertEquals(RelationStage.GOOD_FRIEND, rel2.aToB.stage)
        assertEquals(RelationStage.BEST_FRIEND, rel2.bToA.stage)
        assertEquals(RelationLevel.GOOD_FRIEND, cmd2.restoredLevelAToB)
        assertEquals(RelationLevel.BEST_FRIEND, cmd2.restoredLevelBToA)

        // Control: non-kin 1500 stays BONDED (not capped at BEST_FRIEND).
        assertEquals(RelationLevel.BONDED, DirectionalStance(metricsHigh, RelationStage.NONE, capAtBestFriend = false).level)
    }

    @Test
    fun r03_firstTickSeederRaisesLowDirectionToFloorWithoutLoweringHighAndRepairPreservesPostSeedScores() = runBlocking {
        openEnv("f6-r03").use { env ->
            val d1 = GameDate(200, 6, 14)
            val pair = HeroPair.of(caoCao, caoRen)
            val k = env.session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("S10102"), "Player", 170),
                    currentDate = d1,
                    playerHero = HeroRef(player, "Player"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey

            // Before seed: 800 / 1500 (one below 1100 floor, one above 1100 floor).
            env.db.relationshipDao().upsert(
                RelationshipEntity(
                    campaignKey = k.value,
                    heroAId = pair.heroA.value,
                    heroBId = pair.heroB.value,
                    gameDay = d1.gameDay - 1,
                    favor = 800, respect = 0, gratitude = 0, approval = 0,
                    favorBToA = 1500, respectBToA = 0, gratitudeBToA = 0, approvalBToA = 0,
                    battleCompat = 0, socialCompat = 0,
                    stageAToB = RelationStage.BROTHER, stageBToA = RelationStage.BROTHER,
                    lastInteractionDay = d1.gameDay - 1, cooldownUntilMonthIndex = 0, isReverted = false,
                ),
            )

            // First tick runs HistoricalRelationSeeder before KinshipBondReconciler.
            env.processor.process(
                BridgeSendEventsRequest(
                    campaignKey = k, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = d1,
                            heroes = listOf(
                                HeroSnapshot(player, "Player", gender = HeroGender.MALE),
                                HeroSnapshot(
                                    caoCao, "Cao Cao", gender = HeroGender.MALE,
                                    nativeSocial = NativeSocialSnapshot(
                                        bonds = NativeBondSnapshot(sworn = setOf(caoRen)),
                                        liveFamily = NativeFamilySnapshot(fathers = setOf(caoSong)),
                                    ),
                                ),
                                HeroSnapshot(
                                    caoRen, "Cao Ren", gender = HeroGender.MALE,
                                    nativeSocial = NativeSocialSnapshot(
                                        bonds = NativeBondSnapshot(sworn = setOf(caoCao)),
                                    ),
                                ),
                            ),
                            scenarioProfile = CaoTestData.verifiedCaoProfile(),
                            repairSnapshotId = "snap-r03",
                        ),
                    ),
                ),
            )

            val cmd = env.commands.poll(k, 1L).commands.filterIsInstance<RevokeRelationCommand>().single()
            // Seeder raised 800 -> 1100 and kept 1500 unchanged; repair preserves both and caps restoredLevel at BEST_FRIEND.
            val afterSeedBeforeAck = env.db.relationshipDao().findActivePair(k.value, pair.heroA.value, pair.heroB.value)!!
            assertEquals(1100, afterSeedBeforeAck.favor + afterSeedBeforeAck.respect + afterSeedBeforeAck.gratitude + afterSeedBeforeAck.approval)
            assertEquals(1500, afterSeedBeforeAck.favorBToA + afterSeedBeforeAck.respectBToA + afterSeedBeforeAck.gratitudeBToA + afterSeedBeforeAck.approvalBToA)
            assertEquals(RelationLevel.BEST_FRIEND, cmd.restoredLevelAToB)
            assertEquals(RelationLevel.BEST_FRIEND, cmd.restoredLevelBToA)

            env.commands.ack(
                BridgeAckCommandsRequest(
                    campaignKey = k,
                    sessionEpoch = 1L,
                    commandIds = listOf(cmd.commandId),
                    appliedGameDay = d1.gameDay,
                    repairResults = listOf(
                        BondRepairResult(cmd.commandId, pair, BondRepairStatus.APPLIED, RelationLevel.BEST_FRIEND, RelationLevel.BEST_FRIEND),
                    ),
                ),
            )
            val afterAck = env.db.relationshipDao().findActivePair(k.value, pair.heroA.value, pair.heroB.value)!!
            assertEquals(1100, afterAck.favor + afterAck.respect + afterAck.gratitude + afterAck.approval)
            assertEquals(1500, afterAck.favorBToA + afterAck.respectBToA + afterAck.gratitudeBToA + afterAck.approvalBToA)
            assertTrue(env.db.socialBondDao().findActiveByCampaign(k.value).isEmpty())
        }
    }

    @Test
    fun r04_directKinSameBloodNonPositiveNullRestoredLevelPendingFence() = runBlocking {
        val evidence = caoFamilyEvidence("camp-r04")
        val directPair = HeroPair.of(caoCao, caoDe)
        val extPair = HeroPair.of(caoCao, caoRen)
        val heroes = listOf(
            HeroSnapshot(player, "Player", gender = HeroGender.MALE),
            HeroSnapshot(caoCao, "Cao Cao", gender = HeroGender.MALE, nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(caoDe, caoRen)))),
            HeroSnapshot(caoDe, "Cao De", gender = HeroGender.MALE, nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(caoCao)))),
            HeroSnapshot(caoRen, "Cao Ren", gender = HeroGender.MALE, nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(caoCao)))),
        )
        val episodes = listOf(
            SocialBondEntity(id = 1, campaignKey = "camp-r04", heroAId = directPair.heroA.value, heroBId = directPair.heroB.value, bondType = BondType.SWORN_BOND, status = SocialBondStatus.ACTIVE, source = SocialBondSource.NATIVE, startedDay = 1),
            SocialBondEntity(id = 2, campaignKey = "camp-r04", heroAId = extPair.heroA.value, heroBId = extPair.heroB.value, bondType = BondType.SWORN_BOND, status = SocialBondStatus.ACTIVE, source = SocialBondSource.NATIVE, startedDay = 1),
        )

        var seq = 0
        val diff = KinshipBondReconciler.reconcile(
            playerHeroId = player,
            gameDay = 74569,
            heroes = heroes,
            relationships = mapOf(
                directPair to Relationship(
                    pair = directPair, bond = BondType.SWORN_BOND,
                    aToB = DirectionalStance(RelationMetrics(favor = 750), RelationStage.BROTHER),
                    bToA = DirectionalStance(RelationMetrics(favor = 750), RelationStage.BROTHER),
                ),
                extPair to Relationship(
                    pair = extPair, bond = BondType.SWORN_BOND,
                    aToB = DirectionalStance(RelationMetrics(favor = 0), RelationStage.BROTHER),
                    bToA = DirectionalStance(RelationMetrics(favor = -150), RelationStage.BROTHER),
                ),
            ),
            activeBondEpisodes = episodes,
            familyEvidence = evidence,
            pendingBondPairs = emptySet(),
            nextCommandId = { CommandId("cmd-r04-${++seq}") },
        )

        val directRel = diff.updatedRelationships.single { it.pair == directPair }
        val directCmd = diff.commands.single { it.pair == directPair }
        assertEquals(RelationStage.SAME_BLOOD, directRel.aToB.stage)
        assertEquals(RelationStage.SAME_BLOOD, directRel.bToA.stage)
        assertNull(directCmd.restoredLevelAToB, "Direct kin SAME_BLOOD does not force extended-kin restoredLevel")
        assertNull(directCmd.restoredLevelBToA, "Direct kin SAME_BLOOD does not force extended-kin restoredLevel")

        val extCmd = diff.commands.single { it.pair == extPair }
        assertNull(extCmd.restoredLevelAToB, "Zero points must not produce positive restoredLevel")
        assertNull(extCmd.restoredLevelBToA, "Negative points must not produce positive restoredLevel")

        // Pending ACK fences pair from duplicate repair queueing.
        val fencedDiff = KinshipBondReconciler.reconcile(
            playerHeroId = player,
            gameDay = 74569,
            heroes = heroes,
            relationships = mapOf(
                extPair to Relationship(pair = extPair, bond = BondType.SWORN_BOND, metrics = RelationMetrics(favor = 1100)),
            ),
            activeBondEpisodes = listOf(episodes[1]),
            familyEvidence = evidence,
            pendingBondPairs = setOf(extPair),
            nextCommandId = { CommandId("cmd-should-not-emit") },
        )
        assertTrue(fencedDiff.commands.none { it.pair == extPair }, "Pending ACK pair must be fenced from duplicate repair")
    }
}
