package io.github.hvtklab.heroai.server.infra.database

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryEntity
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemorySource
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Covers Room `12 → 13` migration scenarios M01–M10, SQL invariants, rollback, and index plans (`#81`).
 */
class Migration12To13Test {
    private fun createV12Base(dbFile: File) {
        runTest {
            val init = openHeroAiDatabase(dbFile.absolutePath)
            try {
                // Trigger lazy schema creation for untouched tables (memories, fts, hero_directory, etc.).
                init.campaignDao().findByKey("init")
                init.memoryDao().insert(
                    MemoryEntity(
                        campaignKey = "c1",
                        gameDay = 100,
                        source = MemorySource.MOD_SIMULATION,
                        category = MemoryCategory.MILESTONE,
                        content = "Peach Garden Oath memory",
                    ),
                )
            } finally {
                init.close()
            }
        }
        BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
            conn.execSQL("DROP TABLE bond_evidence_edges")
            conn.execSQL("DROP TABLE bond_evidence_coverage")
            conn.execSQL("DROP TABLE social_bonds")
            conn.execSQL("DROP TABLE relationships")
            conn.execSQL(
                """CREATE TABLE relationships (
                    campaign_key TEXT NOT NULL, hero_a_id TEXT NOT NULL, hero_b_id TEXT NOT NULL, game_day INTEGER NOT NULL,
                    favor INTEGER NOT NULL, respect INTEGER NOT NULL, gratitude INTEGER NOT NULL, approval INTEGER NOT NULL,
                    favor_b_to_a INTEGER NOT NULL DEFAULT 0, respect_b_to_a INTEGER NOT NULL DEFAULT 0,
                    gratitude_b_to_a INTEGER NOT NULL DEFAULT 0, approval_b_to_a INTEGER NOT NULL DEFAULT 0,
                    battle_compat INTEGER NOT NULL, social_compat INTEGER NOT NULL,
                    special_role TEXT, stage_a_to_b TEXT NOT NULL DEFAULT 'NONE', stage_b_to_a TEXT NOT NULL DEFAULT 'NONE',
                    last_interaction_day INTEGER NOT NULL, cooldown_until_month_index INTEGER NOT NULL, is_reverted INTEGER NOT NULL,
                    PRIMARY KEY(campaign_key, hero_a_id, hero_b_id, game_day)
                )""",
            )
            conn.execSQL("CREATE INDEX index_relationships_campaign_key_is_reverted_game_day ON relationships (campaign_key, is_reverted, game_day)")
            conn.execSQL("CREATE INDEX index_relationships_campaign_key_hero_a_id_hero_b_id_is_reverted_game_day ON relationships (campaign_key, hero_a_id, hero_b_id, is_reverted, game_day)")
            conn.execSQL(
                """CREATE TABLE special_relations (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    campaign_key TEXT NOT NULL,
                    owner_id TEXT NOT NULL,
                    partner_id TEXT NOT NULL,
                    role TEXT NOT NULL,
                    status TEXT NOT NULL,
                    source TEXT NOT NULL,
                    started_day INTEGER NOT NULL,
                    ended_day INTEGER,
                    end_reason TEXT,
                    is_reverted INTEGER NOT NULL DEFAULT 0
                )""",
            )
            conn.execSQL("DROP TABLE IF EXISTS hero_identity_aliases")
            conn.execSQL("DROP TABLE IF EXISTS hero_identity_coverage")
            conn.execSQL("DROP TABLE IF EXISTS hero_directory")
            conn.execSQL(
                """CREATE TABLE hero_directory (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    campaign_key TEXT NOT NULL,
                    hero_id TEXT NOT NULL,
                    name TEXT NOT NULL,
                    status TEXT NOT NULL,
                    observed_day INTEGER NOT NULL,
                    is_reverted INTEGER NOT NULL
                )""",
            )
            conn.execSQL("CREATE INDEX index_hero_directory_campaign_key_hero_id_observed_day_is_reverted ON hero_directory (campaign_key, hero_id, observed_day, is_reverted)")
            conn.execSQL("CREATE INDEX index_hero_directory_campaign_key_is_reverted_observed_day ON hero_directory (campaign_key, is_reverted, observed_day)")
            conn.execSQL("PRAGMA user_version = 12")
        }
    }

    private fun seedRichV12Fixture(conn: SQLiteConnection) {
        // Campaigns
        conn.execSQL("INSERT INTO campaigns VALUES ('c1', 'p1', 'S1', 'Player', 160, NULL, 190, 5, 1, 150, 140, 100, 1)")
        conn.execSQL("INSERT INTO campaigns VALUES ('c2', 'p1', 'S2', 'Player2', 160, NULL, 190, 5, 1, 150, 140, 100, 1)")

        // Hero directory preserved
        conn.execSQL("INSERT INTO hero_directory (campaign_key, hero_id, name, status, observed_day, is_reverted) VALUES ('c1', 'h_a', 'Hero A', 'ACTIVE', 100, 0)")

        // M01/M02: Blood labels dropped from both tables; metrics, stages, cooldown preserved.
        conn.execSQL("INSERT INTO special_relations (id, campaign_key, owner_id, partner_id, role, status, source, started_day, ended_day, end_reason, is_reverted) VALUES (1, 'c1', 'h_a', 'h_dad', 'FATHER', 'ACTIVE', 'NATIVE', 10, NULL, NULL, 0)")
        conn.execSQL("INSERT INTO relationships VALUES ('c1', 'h_a', 'h_dad', 100, 500, 10, 20, 30, 400, 5, 6, 7, 3, 2, 'FATHER', 'SAME_BLOOD', 'SAME_BLOOD', 90, 123, 0)")

        // M03: Bidirectional SWORN_BOND merged into 1 episode; single-direction BELOVED preserved.
        conn.execSQL("INSERT INTO special_relations VALUES (2, 'c1', 'h_sworn_1', 'h_sworn_2', 'SWORN_BOND', 'ACTIVE', 'NATIVE', 20, NULL, NULL, 0)")
        conn.execSQL("INSERT INTO special_relations VALUES (3, 'c1', 'h_sworn_2', 'h_sworn_1', 'SWORN_BOND', 'ACTIVE', 'NATIVE', 25, NULL, NULL, 0)")
        conn.execSQL("INSERT INTO special_relations VALUES (4, 'c1', 'h_single_a', 'h_single_b', 'BELOVED', 'ACTIVE', 'NATIVE', 30, NULL, NULL, 0)")

        // M04: Score-only bond (no special_relations rows) -> LEGACY / UNVERIFIED.
        conn.execSQL("INSERT INTO relationships VALUES ('c1', 'h_score_a', 'h_score_b', 100, 900, 0, 0, 0, 900, 0, 0, 0, 0, 0, 'LOVER', 'LOVER', 'LOVER', 95, 0, 0)")

        // M05: Ended SPOUSE with no active row is NOT resurrected by stale score special_role.
        conn.execSQL("INSERT INTO special_relations VALUES (5, 'c1', 'h_end_a', 'h_end_b', 'SPOUSE', 'ENDED', 'NATIVE', 10, 50, 'PARTNER_DIED', 0)")
        conn.execSQL("INSERT INTO relationships VALUES ('c1', 'h_end_a', 'h_end_b', 40, 1000, 0, 0, 0, 1000, 0, 0, 0, 0, 0, 'SPOUSE', 'COUPLE', 'COUPLE', 40, 0, 0)")

        // M06: Active SPOUSE beats score BELOVED without overwriting or emitting DIVORCED.
        conn.execSQL("INSERT INTO special_relations VALUES (6, 'c1', 'h_win_a', 'h_win_b', 'SPOUSE', 'ACTIVE', 'NATIVE', 15, NULL, NULL, 0)")
        conn.execSQL("INSERT INTO relationships VALUES ('c1', 'h_win_a', 'h_win_b', 100, 1000, 0, 0, 0, 1000, 0, 0, 0, 0, 0, 'BELOVED', 'GIRLFRIEND', 'GIRLFRIEND', 99, 0, 0)")

        // M09: Reverted branch & second campaign with same hero IDs isolated.
        conn.execSQL("INSERT INTO special_relations VALUES (7, 'c1', 'h_sworn_1', 'h_sworn_2', 'SPOUSE', 'ACTIVE', 'NATIVE', 160, NULL, NULL, 1)")
        conn.execSQL("INSERT INTO special_relations VALUES (8, 'c2', 'h_sworn_1', 'h_sworn_2', 'BELOVED', 'ACTIVE', 'NATIVE', 10, NULL, NULL, 0)")

        // M07: Pending commands with _kinship.rowIds (mappable active, _refused, reopenable acked, unmappable).
        val mappable = """{"type":"revoke_relation","commandId":"cmd-map","pair":{"heroA":"h_sworn_1","heroB":"h_sworn_2"},"relation":"SWORN_BOND","repairSnapshotId":"snap1","_kinship":{"rowIds":[2,3],"role":"SWORN_BOND","reverse":"SWORN_BOND"}}"""
        val refused = """{"type":"revoke_relation","commandId":"cmd-ref","pair":{"heroA":"h_sworn_1","heroB":"h_sworn_2"},"relation":"SWORN_BOND","repairSnapshotId":"snap1","_refused":true,"_kinship":{"rowIds":[2],"role":"SWORN_BOND","reverse":"SWORN_BOND"}}"""
        val reopenable = """{"type":"revoke_relation","commandId":"cmd-ack","pair":{"heroA":"h_single_a","heroB":"h_single_b"},"relation":"BELOVED","repairSnapshotId":"snap1","_kinship":{"rowIds":[4],"role":"BELOVED","reverse":"BELOVED"}}"""
        val unmappable = """{"type":"revoke_relation","commandId":"cmd-bad","pair":{"heroA":"h_a","heroB":"h_dad"},"relation":"SWORN_BOND","repairSnapshotId":"snap1","_kinship":{"rowIds":[1],"role":"SWORN_BOND","reverse":"SWORN_BOND"}}"""

        conn.execSQL("INSERT INTO pending_commands (command_id, campaign_key, game_day, payload_json, acked, applied_game_day, is_reverted) VALUES ('cmd-map', 'c1', 100, '$mappable', 0, NULL, 0)")
        conn.execSQL("INSERT INTO pending_commands (command_id, campaign_key, game_day, payload_json, acked, applied_game_day, is_reverted) VALUES ('cmd-ref', 'c1', 100, '$refused', 1, 100, 0)")
        conn.execSQL("INSERT INTO pending_commands (command_id, campaign_key, game_day, payload_json, acked, applied_game_day, is_reverted) VALUES ('cmd-ack', 'c1', 100, '$reopenable', 1, 120, 0)")
        conn.execSQL("INSERT INTO pending_commands (command_id, campaign_key, game_day, payload_json, acked, applied_game_day, is_reverted) VALUES ('cmd-bad', 'c1', 100, '$unmappable', 0, NULL, 0)")
    }

    @Test
    fun m01_to_m10_migratesRichV12FixtureSafelyAndSatisfiesInvariantsAndQueryPlans() = runTest {
        val dir = Files.createTempDirectory("migration-12-13-rich").toFile()
        val dbFile = File(dir, "memory.db")
        try {
            createV12Base(dbFile)
            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn -> seedRichV12Fixture(conn) }

            val db = openHeroAiDatabase(dbFile.absolutePath)
            try {
                // M01/M02: Metrics, stages, cooldown, directory, memories, FTS intact.
                val dadRel = db.relationshipDao().findActivePair("c1", "h_a", "h_dad")!!
                assertEquals(500, dadRel.favor)
                assertEquals(400, dadRel.favorBToA)
                assertEquals(123, dadRel.cooldownUntilMonthIndex)
                assertEquals(1, db.memoryDao().searchActiveFts("c1", "Peach").size)
                assertEquals("Hero A", db.heroDirectoryDao().findLatestAt("c1", 100).single().name)

                val c1Bonds = db.socialBondDao().findAllByCampaign("c1")
                // M01: No blood row migrated.
                assertTrue(c1Bonds.none { it.heroAId == "h_a" || it.heroBId == "h_a" })
                // M03: Merged sworn (earliest startedDay = 20) + preserved single-direction BELOVED.
                val mergedSworn = c1Bonds.single { it.heroAId == "h_sworn_1" && it.heroBId == "h_sworn_2" }
                assertEquals(BondType.SWORN_BOND, mergedSworn.bondType)
                assertEquals(SocialBondStatus.ACTIVE, mergedSworn.status)
                assertEquals(20, mergedSworn.startedDay)
                val singleBeloved = c1Bonds.single { it.heroAId == "h_single_a" && it.heroBId == "h_single_b" }
                assertEquals(BondType.BELOVED, singleBeloved.bondType)
                assertEquals(SocialBondStatus.ACTIVE, singleBeloved.status)
                // M04: Score-only -> LEGACY / UNVERIFIED.
                val scoreOnly = c1Bonds.single { it.heroAId == "h_score_a" && it.heroBId == "h_score_b" }
                assertEquals(BondType.LOVER, scoreOnly.bondType)
                assertEquals(SocialBondStatus.UNVERIFIED, scoreOnly.status)
                assertEquals(SocialBondSource.LEGACY, scoreOnly.source)
                // M05: Ended SPOUSE NOT resurrected.
                val ended = c1Bonds.single { it.heroAId == "h_end_a" && it.heroBId == "h_end_b" }
                assertEquals(SocialBondStatus.ENDED, ended.status)
                assertEquals(SocialBondEndReason.PARTNER_DIED, ended.endReason)
                // M06: Active SPOUSE beats score BELOVED.
                val winner = c1Bonds.single { it.heroAId == "h_win_a" && it.heroBId == "h_win_b" }
                assertEquals(BondType.SPOUSE, winner.bondType)
                assertEquals(SocialBondStatus.ACTIVE, winner.status)
                // M09: c2 isolated.
                assertEquals(BondType.BELOVED, db.socialBondDao().findActiveByCampaign("c2").single().bondType)
                assertEquals(0, db.socialBondDao().countDuplicateActivePairs("c1"))

                // M07: Pending commands remapped; unmappable persistently invalidated.
                val unacked = db.pendingCommandDao().findUnacked("c1")
                assertEquals(listOf("cmd-map"), unacked.map { it.commandId })
                assertTrue(unacked.single().payloadJson.contains("\"episodeIds\":[${mergedSworn.id}]"))
                assertTrue(!unacked.single().payloadJson.contains("\"rowIds\""))
            } finally {
                db.close()
            }

            // M10: Check raw SQL invariants, dropped legacy table/column, unmappable state, and EXPLAIN QUERY PLAN.
            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                conn.prepare("SELECT COUNT(*) FROM sqlite_master WHERE name = 'special_relations'").use {
                    assertTrue(it.step())
                    assertEquals(0L, it.getLong(0))
                }
                conn.prepare("PRAGMA table_info(relationships)").use {
                    val cols = mutableListOf<String>()
                    while (it.step()) cols += it.getText(1)
                    assertTrue("special_role" !in cols, "relationships.special_role must be dropped")
                }
                conn.prepare("SELECT is_reverted, acked, applied_game_day, payload_json FROM pending_commands WHERE command_id = 'cmd-bad'").use {
                    assertTrue(it.step())
                    assertEquals(1L, it.getLong(0))
                    assertEquals(1L, it.getLong(1))
                    assertTrue(it.isNull(2))
                    assertTrue(it.getText(3).contains("\"_invalidated\":true"))
                }
                conn.prepare("SELECT payload_json FROM pending_commands WHERE command_id = 'cmd-ref'").use {
                    assertTrue(it.step())
                    assertTrue(it.getText(0).contains("\"_refused\":true"))
                    assertTrue(it.getText(0).contains("\"episodeIds\""))
                }
                conn.prepare("SELECT payload_json FROM pending_commands WHERE command_id = 'cmd-ack'").use {
                    assertTrue(it.step())
                    assertTrue(it.getText(0).contains("\"episodeIds\""))
                }
                // Minimum SQL invariant 1: active duplicate pairs == 0.
                conn.prepare(
                    """SELECT campaign_key, hero_a_id, hero_b_id, COUNT(*)
                        FROM social_bonds
                        WHERE is_reverted = 0 AND status = 'ACTIVE'
                        GROUP BY campaign_key, hero_a_id, hero_b_id
                        HAVING COUNT(*) > 1""",
                ).use { assertTrue(!it.step(), "Duplicate active pairs invariant violated") }
                // Minimum SQL invariant 2: zero dangling unacked _kinship repairs.
                conn.prepare(
                    """SELECT command_id FROM pending_commands
                        WHERE is_reverted = 0 AND acked = 0 AND payload_json LIKE '%"_kinship"%'
                        AND (payload_json NOT LIKE '%"episodeIds"%' OR payload_json LIKE '%"rowIds"%')""",
                ).use { assertTrue(!it.step(), "Dangling _kinship repair invariant violated") }
                // EXPLAIN QUERY PLAN verifies Room index names exist and are used.
                conn.prepare("EXPLAIN QUERY PLAN SELECT * FROM social_bonds WHERE campaign_key = 'c1' AND is_reverted = 0 AND status = 'ACTIVE'").use {
                    val details = buildString { while (it.step()) appendLine(it.getText(3)) }
                    assertTrue(details.contains("index_social_bonds_"), "Expected social_bonds index usage, got: $details")
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun m08_failedBeforeSwapRollsBackCleanlyAndRetrySucceeds() = runTest {
        val dir = Files.createTempDirectory("migration-12-13-rollback").toFile()
        val dbFile = File(dir, "memory.db")
        try {
            createV12Base(dbFile)
            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                seedRichV12Fixture(conn)
                conn.execSQL("BEGIN TRANSACTION")
                assertFailsWith<IllegalStateException> {
                    migrate12To13Internal(conn, beforeSwapHook = { throw IllegalStateException("simulated_crash") })
                }
                conn.execSQL("ROLLBACK")
                // Original tables must still be intact.
                conn.prepare("SELECT COUNT(*) FROM special_relations").use {
                    assertTrue(it.step())
                    assertEquals(8L, it.getLong(0))
                }
            }
            // Retry via normal Room migration succeeds cleanly.
            val db = openHeroAiDatabase(dbFile.absolutePath)
            try {
                assertEquals(0, db.socialBondDao().countDuplicateActivePairs("c1"))
                assertTrue(db.socialBondDao().findActiveByCampaign("c1").isNotEmpty())
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun m01_upgradesFromV9V10V11ThroughV13WithoutErrors() = runTest {
        for (version in listOf(9, 10, 11)) {
            val dir = Files.createTempDirectory("migration-v$version-to-13").toFile()
            val dbFile = File(dir, "memory.db")
            try {
                createV12Base(dbFile)
                BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                    conn.execSQL("INSERT INTO campaigns VALUES ('c1', 'p1', 'S1', 'Player', 160, NULL, 190, 5, 1, 150, 140, 100, 1)")
                    conn.execSQL("INSERT INTO special_relations VALUES (1, 'c1', 'a', 'b', 'SWORN_BOND', 'ACTIVE', 'NATIVE', 10, NULL, NULL, 0)")
                    if (version <= 11) {
                        conn.execSQL("DROP TABLE hero_directory")
                    }
                    if (version <= 10) {
                        conn.execSQL("DROP TABLE organization_evidence_edges")
                        conn.execSQL("DROP TABLE organization_evidence_coverage")
                    }
                    if (version <= 9) {
                        conn.execSQL("DROP TABLE family_evidence_edges")
                        conn.execSQL("DROP TABLE family_evidence_coverage")
                    }
                    conn.execSQL("PRAGMA user_version = $version")
                }
                val db = openHeroAiDatabase(dbFile.absolutePath)
                try {
                    assertEquals(BondType.SWORN_BOND, db.socialBondDao().findActiveByCampaign("c1").single().bondType)
                    assertEquals(0, db.socialBondDao().countDuplicateActivePairs("c1"))
                } finally {
                    db.close()
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }
}
