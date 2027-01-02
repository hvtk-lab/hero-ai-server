package io.github.hvtklab.heroai.server.service

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.session.ContractProtocol
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceType
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.SqlDiagnostics
import io.github.hvtklab.heroai.server.infra.database.SqlStatementCounts
import io.github.hvtklab.heroai.server.infra.database.entity.BondEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.HeroDirectoryEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class LookupBondEvidenceOptimizationTest {
    private fun edge(
        campaignKey: String,
        owner: String,
        target: String,
        slot: BondEvidenceSlot,
        type: BondEvidenceType,
        observedDay: Int,
        endedDay: Int? = null,
        isReverted: Boolean = false,
    ): BondEvidenceEdgeEntity = BondEvidenceEdgeEntity(
        campaignKey = campaignKey,
        ownerId = owner,
        targetId = target,
        slot = slot,
        bondType = type,
        observedDay = observedDay,
        endedDay = endedDay,
        isReverted = isReverted,
    )

    @Test
    fun r2_2_scopedBondQueryMatchesWholeCampaignAcrossAllEdgeCasesAndUsesIndex() = runBlocking {
        val tempDir = Files.createTempDirectory("r2-2-parity").toFile()
        val dbPath = File(tempDir, "memory.db").absolutePath
        val driver = BundledSQLiteDriver()
        val db = openHeroAiDatabase(dbPath, driver)
        try {
            val tx = RoomTransactionRunner(db)
            val proofs = ScenarioProofStore()
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                bondEvidenceDao = db.bondEvidenceDao(),
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val overview = SocialOverviewService.fromDatabase(db, session, tx, proofs)
            val loader = WorldContextLoader(
                db.familyEvidenceDao(), db.organizationEvidenceDao(), db.heroDirectoryDao(), db.relationshipDao(),
                socialBondDao = db.socialBondDao(), bondEvidenceDao = db.bondEvidenceDao(),
            )

            val player = HeroId("hero_a")
            val partnerB = HeroId("hero_b")
            val partnerC = HeroId("hero_c")
            val partnerD = HeroId("hero_d")
            val partnerE = HeroId("hero_e")
            val partnerF = HeroId("hero_f")
            val partnerG = HeroId("hero_g")
            val npcX = HeroId("npc_x")
            val npcY = HeroId("npc_y")

            val day10 = GameDate(190, 1, 10)
            val day15 = GameDate(190, 1, 15)
            val day20 = GameDate(190, 1, 20)

            val key1 = session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("s1"), "Hero A", 155),
                    currentDate = day15,
                    playerHero = HeroRef(player, "Hero A"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey.value
            val key2 = "other-campaign-same-hero-ids"

            // Populate directory for heroes in key1.
            val dirEntries = listOf(player, partnerB, partnerC, partnerD, partnerE, partnerF, partnerG, npcX, npcY).map { id ->
                HeroDirectoryEntity(
                    campaignKey = key1,
                    heroId = id.value,
                    name = "Name ${id.value}",
                    status = io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus.ACTIVE,
                    observedDay = day10.gameDay,
                )
            }
            db.heroDirectoryDao().insertAll(dirEntries)

            // Relationships: directional 40/0 (neutral), non-neutral, and family-backed neutral score.
            db.relationshipDao().upsertAll(listOf(
                // A <-> B: 40/0 directional score (neutral on both sides) + ACTIVE sworn bond.
                RelationshipEntity(key1, player.value, partnerB.value, day10.gameDay, favor = 40, favorBToA = 0),
                // A <-> C: non-neutral 120/0 (ACQUAINTANCE for A->C, UNACQUAINTED for C->A).
                RelationshipEntity(key1, player.value, partnerC.value, day10.gameDay, favor = 120, favorBToA = 0, stageAToB = RelationStage.NONE),
                // A <-> G: 40/0 neutral score only (no bond/family) -> must not create a row for A.
                RelationshipEntity(key1, player.value, partnerG.value, day10.gameDay, favor = 40, favorBToA = 0),
            ))

            // Episodes: ACTIVE (A-B), UNVERIFIED (A-D), ENDED (A-E).
            db.socialBondDao().insert(SocialBondEntity(
                campaignKey = key1, heroAId = player.value, heroBId = partnerB.value,
                bondType = BondType.SWORN_BOND, status = SocialBondStatus.ACTIVE,
                source = SocialBondSource.NATIVE, startedDay = day10.gameDay,
            ))
            db.socialBondDao().insert(SocialBondEntity(
                campaignKey = key1, heroAId = player.value, heroBId = partnerD.value,
                bondType = BondType.LOVER, status = SocialBondStatus.UNVERIFIED,
                source = SocialBondSource.LEGACY, startedDay = day10.gameDay,
            ))
            db.socialBondDao().insert(SocialBondEntity(
                campaignKey = key1, heroAId = player.value, heroBId = partnerE.value,
                bondType = BondType.BELOVED, status = SocialBondStatus.ENDED,
                source = SocialBondSource.NATIVE, startedDay = day10.gameDay, endedDay = day15.gameDay,
            ))

            // Bond edges: A->B & B->A, one-way C->A (incoming only!), unclassified romance F->A,
            // ended on cutoff (endedDay = 15), ended after cutoff (endedDay = 20), reverted, future, same-day edit,
            // unrelated NPC X->Y, and second campaign with same hero IDs!
            db.bondEvidenceDao().insertEdges(listOf(
                edge(key1, player.value, partnerB.value, BondEvidenceSlot.SWORN, BondEvidenceType.SWORN_BOND, day10.gameDay),
                edge(key1, partnerB.value, player.value, BondEvidenceSlot.SWORN, BondEvidenceType.SWORN_BOND, day10.gameDay),
                // One-way incoming edge pointing ONLY into selected (C -> A):
                edge(key1, partnerC.value, player.value, BondEvidenceSlot.ROMANCE, BondEvidenceType.LOVER, day10.gameDay),
                // Unclassified romance pointing into A (F -> A):
                edge(key1, partnerF.value, player.value, BondEvidenceSlot.ROMANCE, BondEvidenceType.ROMANCE_UNCLASSIFIED, day15.gameDay),
                // Ended strictly at cutoffDay (excluded at day15, included after rewind to day14!):
                edge(key1, partnerE.value, player.value, BondEvidenceSlot.ROMANCE, BondEvidenceType.BELOVED, day10.gameDay, endedDay = day15.gameDay),
                // Ended after cutoffDay (included at day15):
                edge(key1, player.value, partnerD.value, BondEvidenceSlot.ROMANCE, BondEvidenceType.LOVER, day10.gameDay, endedDay = day20.gameDay),
                // Reverted edge (excluded):
                edge(key1, player.value, partnerG.value, BondEvidenceSlot.SPOUSE, BondEvidenceType.SPOUSE, day10.gameDay, isReverted = true),
                // Future edge (excluded at day15):
                edge(key1, player.value, partnerG.value, BondEvidenceSlot.SPOUSE, BondEvidenceType.SPOUSE, day20.gameDay),
                // Unrelated NPC pair:
                edge(key1, npcX.value, npcY.value, BondEvidenceSlot.SWORN, BondEvidenceType.SWORN_BOND, day10.gameDay),
                // Second campaign with identical hero IDs (must never leak):
                edge(key2, player.value, partnerG.value, BondEvidenceSlot.SPOUSE, BondEvidenceType.SPOUSE, day10.gameDay),
            ))

            // Verify EXPLAIN QUERY PLAN uses indexes (no SCAN bond_evidence_edges).
            driver.open(dbPath).use { conn ->
                conn.prepare(
                    """EXPLAIN QUERY PLAN
                        SELECT * FROM bond_evidence_edges
                        WHERE id IN (
                            SELECT id FROM bond_evidence_edges
                            WHERE campaign_key = ? AND owner_id = ? AND is_reverted = 0
                              AND observed_day <= ? AND (ended_day IS NULL OR ended_day > ?)
                            UNION
                            SELECT id FROM bond_evidence_edges
                            WHERE campaign_key = ? AND target_id = ? AND is_reverted = 0
                              AND observed_day <= ? AND (ended_day IS NULL OR ended_day > ?)
                        )
                        ORDER BY observed_day ASC, id ASC""",
                ).use { stmt ->
                    stmt.bindText(1, key1)
                    stmt.bindText(2, player.value)
                    stmt.bindLong(3, day15.gameDay.toLong())
                    stmt.bindLong(4, day15.gameDay.toLong())
                    stmt.bindText(5, key1)
                    stmt.bindText(6, player.value)
                    stmt.bindLong(7, day15.gameDay.toLong())
                    stmt.bindLong(8, day15.gameDay.toLong())
                    val details = mutableListOf<String>()
                    while (stmt.step()) {
                        details += stmt.getText(3)
                    }
                    assertTrue(details.isNotEmpty())
                    assertTrue(
                        details.none { it.startsWith("SCAN bond_evidence_edges") },
                        "Expected index seek on bond_evidence_edges, got plan: $details",
                    )
                }
            }

            // Compare scoped vs whole-campaign SnapshotWorldContext for every hero at day15!
            val roster = dirEntries.associate { it.heroId to it.name }
            for (selected in listOf(player, partnerB, partnerC, partnerD, partnerE, partnerF, partnerG)) {
                val allEdges = db.bondEvidenceDao().findEdgesAt(key1, day15.gameDay)
                val scopedEdges = db.bondEvidenceDao().findEdgesByHeroAt(key1, selected.value, day15.gameDay)
                val expectedForHero = allEdges.filter { it.ownerId == selected.value || it.targetId == selected.value }
                assertEquals(expectedForHero, scopedEdges, "Scoped edges mismatch for ${selected.value}")

                val ev = loader.evidence(key1, day15.gameDay, "s1", null, tolerateUnreadableFamily = true, sessionEpoch = 1L, activeHeroIds = roster.keys)
                val dir = loader.directory(key1, day15.gameDay, roster)
                val rels = db.relationshipDao().findActiveByHero(key1, selected.value, day15.gameDay)
                val bonds = db.socialBondDao().findByHero(key1, selected.value)

                val oldWorld = SnapshotWorldContext(ev, dir, rels, bonds, allEdges, true)
                val newWorld = SnapshotWorldContext(ev, dir, rels, bonds, scopedEdges, true)

                val oldLookup = SocialLookupProjector.project(selected.value, player.value, oldWorld)
                val newLookup = SocialLookupProjector.project(selected.value, player.value, newWorld)
                assertEquals(oldLookup, newLookup, "Lookup DTO mismatch for ${selected.value}")

                if (selected != player) {
                    val oldBlock = selected in SocialBondReconciler.blockingPlayerCrushPartners(
                        player, oldWorld.relationship(selected, player).episodes, oldWorld.relationship(selected, player).nativeBonds,
                    )
                    val newBlock = selected in SocialBondReconciler.blockingPlayerCrushPartners(
                        player, newWorld.relationship(selected, player).episodes, newWorld.relationship(selected, player).nativeBonds,
                    )
                    assertEquals(oldBlock, newBlock, "canMarkCrush blocking mismatch for ${selected.value}")
                    assertEquals(oldBlock, loader.hasBlockingCrushBond(key1, day15.gameDay, player, selected))
                }
            }

            // Explicit behavioral assertions:
            // - One-way incoming edge (C -> A) IS returned by findEdgesByHeroAt for A (owner != A, target == A).
            assertTrue(
                db.bondEvidenceDao().findEdgesByHeroAt(key1, player.value, day15.gameDay)
                    .any { it.ownerId == partnerC.value && it.targetId == player.value && it.bondType == BondEvidenceType.LOVER },
            )
            // - Unclassified romance (F -> A) blocks Crush on F!
            assertFalse(overview.journal(key1, 1L, partnerF).canMarkCrush)
            // - Partner G has only reverted/future/other-campaign edges and 40/0 neutral score -> Crush ALLOWED, not in A's Lookup.
            assertTrue(overview.journal(key1, 1L, partnerG).canMarkCrush)
            val aLookup = requireNotNull(overview.journal(key1, 1L, player).lookup)
            assertFalse(aLookup.rows.any { it.partner.heroId == partnerG })
            // - Partner C (120/0 directional score): visible in A's Lookup (favor=120), while A is NOT visible in C's Lookup (favor=0).
            val cRowInA = aLookup.rows.single { it.partner.heroId == partnerC }
            assertEquals(120, cRowInA.score?.metrics?.favor)
            assertFalse(requireNotNull(overview.journal(key1, 1L, partnerC).lookup).rows.any { it.partner.heroId == player })
            // - Partner B (40/0 neutral score + SWORN_BOND): visible in A's Lookup with favor=40, and in B's Lookup with favor=0!
            val bRowInA = aLookup.rows.single { it.partner.heroId == partnerB }
            assertEquals(40, bRowInA.score?.metrics?.favor)
            val aRowInB = requireNotNull(overview.journal(key1, 1L, partnerB).lookup).rows.single { it.partner.heroId == player }
            assertEquals(0, aRowInB.score?.metrics?.favor)

            // Rewind to day14 reopens edge E->A (endedDay=15) and reverts future/day15 edges (F->A)!
            db.bondEvidenceDao().markRevertedAfter(key1, GameDate(190, 1, 14).gameDay)
            val afterRewindAll = db.bondEvidenceDao().findEdgesAt(key1, GameDate(190, 1, 14).gameDay)
            val afterRewindScoped = db.bondEvidenceDao().findEdgesByHeroAt(key1, player.value, GameDate(190, 1, 14).gameDay)
            assertEquals(
                afterRewindAll.filter { it.ownerId == player.value || it.targetId == player.value },
                afterRewindScoped,
            )
            assertTrue(afterRewindScoped.any { it.ownerId == partnerE.value && it.targetId == player.value })
            assertFalse(afterRewindScoped.any { it.ownerId == partnerF.value })
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun r2_3_growingUnrelatedNpcBondEdgesKeepsSelectedRowsAndSqlCountConstant() = runBlocking {
        val tempDir = Files.createTempDirectory("r2-3-scaling").toFile()
        val driver = BundledSQLiteDriver()
        val diagnostics = SqlDiagnostics(driver)
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath, diagnostics)
        try {
            val tx = RoomTransactionRunner(db)
            val proofs = ScenarioProofStore()
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
            )
            val overview = SocialOverviewService.fromDatabase(db, session, tx, proofs)
            val player = HeroId("hero_0")
            val partner = HeroId("hero_1")
            val day = GameDate(190, 2, 1)

            val key = session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("scale"), "Player", 155),
                    currentDate = day,
                    playerHero = HeroRef(player, "Player"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey.value

            db.bondEvidenceDao().insertEdges(listOf(
                edge(key, player.value, partner.value, BondEvidenceSlot.SWORN, BondEvidenceType.SWORN_BOND, day.gameDay),
                edge(key, partner.value, player.value, BondEvidenceSlot.SWORN, BondEvidenceType.SWORN_BOND, day.gameDay),
            ))
            db.familyEvidenceDao().insertEdges(listOf(
                FamilyEvidenceEdgeEntity(
                    campaignKey = key, ownerId = player.value, targetId = "hero_2",
                    source = io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource.LIVE,
                    slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = day.gameDay,
                ),
            ))

            val rowsBefore = db.bondEvidenceDao().findEdgesByHeroAt(key, player.value, day.gameDay).size
            assertEquals(2, rowsBefore)
            val sqlBefore = SqlStatementCounts()
            diagnostics.measure(sqlBefore) {
                assertNotNull(overview.journal(key, 1L, player).lookup)
            }

            // Insert 500 unrelated NPC bond edges.
            val npcEdges = (10 until 510).map { i ->
                edge(key, "npc_$i", "npc_${i + 1}", BondEvidenceSlot.SWORN, BondEvidenceType.SWORN_BOND, day.gameDay)
            }
            db.bondEvidenceDao().insertEdges(npcEdges)

            val rowsAfter = db.bondEvidenceDao().findEdgesByHeroAt(key, player.value, day.gameDay).size
            assertEquals(rowsBefore, rowsAfter, "Selected hero bond edge row count must stay constant as NPC edges grow")

            val sqlAfter = SqlStatementCounts()
            diagnostics.measure(sqlAfter) {
                assertNotNull(overview.journal(key, 1L, player).lookup)
            }
            assertEquals(sqlBefore.reads, sqlAfter.reads, "Lookup SQL read count must not grow with NPC edges")
            assertEquals(0, sqlAfter.repeatedReads, "Lookup must have zero repeated SQL reads")
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
