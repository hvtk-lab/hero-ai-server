package io.github.hvtklab.heroai.server.infra.database

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Covers Room `13 -> 14` AutoMigration (M2 F1, I15): preserves all v13 tables/rows,
 * creates `hero_identity_aliases` and `hero_identity_coverage` with bidirectional indices,
 * starts with unknown initial coverage, and passes SQLite `quick_check`.
 */
class Migration13To14Test {
    @Test
    fun i15_migratesSeededV13DatabaseToV14PreservingDataAndIndices() = runTest {
        val dir = Files.createTempDirectory("migration-13-14-i15").toFile()
        val dbFile = File(dir, "memory.db")
        try {
            // Initialize schema, then downgrade to exact v13 state by dropping v14 tables and setting user_version = 13.
            val init = openHeroAiDatabase(dbFile.absolutePath)
            try {
                init.campaignDao().findByKey("init")
            } finally {
                init.close()
            }
            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                conn.execSQL("DROP TABLE hero_identity_aliases")
                conn.execSQL("DROP TABLE hero_identity_coverage")
                conn.execSQL("DROP TABLE hero_directory")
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
                conn.execSQL(
                    "CREATE INDEX index_hero_directory_campaign_key_hero_id_observed_day_is_reverted " +
                        "ON hero_directory (campaign_key, hero_id, observed_day, is_reverted)",
                )
                conn.execSQL(
                    "CREATE INDEX index_hero_directory_campaign_key_is_reverted_observed_day " +
                        "ON hero_directory (campaign_key, is_reverted, observed_day)",
                )
                conn.execSQL("INSERT INTO campaigns VALUES ('c_guandu', 'WJ10001', 'S10102', 'Cao Cao', 155, NULL, 200, 6, 14, 74569, 74569, 100, 1)")
                conn.execSQL("INSERT INTO hero_directory (campaign_key, hero_id, name, status, observed_day, is_reverted) VALUES ('c_guandu', 'WJ10104', 'Cao Pi', 'ACTIVE', 74569, 0)")
                conn.execSQL(
                    """INSERT INTO relationships (
                        campaign_key, hero_a_id, hero_b_id, game_day,
                        favor, respect, gratitude, approval,
                        favor_b_to_a, respect_b_to_a, gratitude_b_to_a, approval_b_to_a,
                        battle_compat, social_compat,
                        stage_a_to_b, stage_b_to_a, last_interaction_day, cooldown_until_month_index, is_reverted
                    ) VALUES (
                        'c_guandu', 'WJ10031', 'WJ10036', 74569,
                        500, 200, 200, 200,
                        500, 200, 200, 200,
                        2, 2,
                        'NONE', 'NONE', 74569, 0, 0
                    )""",
                )
                conn.execSQL(
                    """INSERT INTO social_bonds (
                        campaign_key, hero_a_id, hero_b_id, bond_type, status, source, started_day, ended_day, end_reason, is_reverted
                    ) VALUES ('c_guandu', 'WJ10031', 'WJ10036', 'SWORN_BOND', 'ACTIVE', 'NATIVE', 74569, NULL, NULL, 0)""",
                )
                conn.execSQL(
                    """INSERT INTO pending_commands (command_id, campaign_key, game_day, payload_json, acked, applied_game_day, is_reverted)
                    VALUES ('cmd-v13', 'c_guandu', 74569, '{"type":"revoke_relation","commandId":"cmd-v13","pair":{"heroA":"WJ10031","heroB":"WJ10036"},"relation":"SWORN_BOND"}', 0, NULL, 0)""",
                )
                conn.execSQL("PRAGMA user_version = 13")
            }

            // Reopen with Room v14 -> AutoMigration(13 -> 14) runs.
            val db = openHeroAiDatabase(dbFile.absolutePath)
            try {
                val rel = db.relationshipDao().findActivePair("c_guandu", "WJ10031", "WJ10036")!!
                assertEquals(500, rel.favor)
                assertEquals(500, rel.favorBToA)
                val bond = db.socialBondDao().findActiveByCampaign("c_guandu").single()
                assertEquals(BondType.SWORN_BOND, bond.bondType)
                assertEquals(SocialBondStatus.ACTIVE, bond.status)
                assertEquals("Cao Pi", db.heroDirectoryDao().findLatestAt("c_guandu", 74569).single().name)
                assertEquals(listOf("cmd-v13"), db.pendingCommandDao().findUnacked("c_guandu").map { it.commandId })
                assertTrue(db.heroIdentityDao().findAliasesAt("c_guandu", 74569).isEmpty())
                assertNull(db.heroIdentityDao().findLatestCoverageAt("c_guandu", 74569))
            } finally {
                db.close()
            }

            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                conn.prepare("PRAGMA user_version").use {
                    assertTrue(it.step())
                    assertEquals(15L, it.getLong(0))
                }
                conn.prepare("PRAGMA quick_check").use {
                    assertTrue(it.step())
                    assertEquals("ok", it.getText(0))
                }
                conn.prepare(
                    "EXPLAIN QUERY PLAN SELECT * FROM hero_identity_aliases WHERE campaign_key = 'c_guandu' AND is_reverted = 0 AND observed_day <= 74569",
                ).use {
                    val plan = buildString { while (it.step()) appendLine(it.getText(3)) }
                    assertTrue(plan.contains("index_hero_identity_aliases_"), "Expected alias index usage, got: $plan")
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
