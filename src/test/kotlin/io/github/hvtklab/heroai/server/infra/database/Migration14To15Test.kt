package io.github.hvtklab.heroai.server.infra.database

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus
import io.github.hvtklab.heroai.server.service.HeroDirectoryRecorder
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Covers Room `14 -> 15` AutoMigration (M2 F2a, L09): adds `pre_birth_death` (DEFAULT 0)
 * to `hero_directory`, preserves all existing rows, heals stale `DECEASED` and unflagged
 * `NOT_IN_PLAY` rows on a covered tick (even on the same gameDay), and passes `PRAGMA quick_check`.
 */
class Migration14To15Test {
    @Test
    fun l09_migratesSeededV14DatabaseToV15AndHealsStaleDeceasedAndUnflaggedNotInPlay() = runTest {
        val dir = Files.createTempDirectory("migration-14-15-l09").toFile()
        val dbFile = File(dir, "memory.db")
        try {
            // Initialize schema, then downgrade hero_directory to exact v14 DDL (no pre_birth_death column).
            val init = openHeroAiDatabase(dbFile.absolutePath)
            try {
                init.campaignDao().findByKey("init")
            } finally {
                init.close()
            }
            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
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
                conn.execSQL(
                    "INSERT INTO campaigns VALUES ('c_guandu', 'WJ10001', 'S10102', 'Cao Cao', 155, NULL, 200, 6, 14, 74569, 74569, 100, 1)",
                )
                conn.execSQL(
                    "INSERT INTO hero_directory (campaign_key, hero_id, name, status, observed_day, is_reverted) " +
                        "VALUES ('c_guandu', 'WJ1005215', 'Cao Kai', 'DECEASED', 74569, 0)",
                )
                conn.execSQL(
                    "INSERT INTO hero_directory (campaign_key, hero_id, name, status, observed_day, is_reverted) " +
                        "VALUES ('c_guandu', 'WJ1014415', 'Cao Huan', 'NOT_IN_PLAY', 74569, 0)",
                )
                conn.execSQL("PRAGMA user_version = 14")
            }

            // Reopen with Room v15 -> AutoMigration(14 -> 15) runs.
            val db = openHeroAiDatabase(dbFile.absolutePath)
            try {
                val before = db.heroDirectoryDao().findLatestAt("c_guandu", 74569).associateBy { it.heroId }
                assertEquals(LookupPartnerStatus.DECEASED, before["WJ1005215"]?.status)
                assertFalse(before["WJ1005215"]!!.preBirthDeath)
                assertEquals(LookupPartnerStatus.NOT_IN_PLAY, before["WJ1014415"]?.status)
                assertFalse(before["WJ1014415"]!!.preBirthDeath)

                // Covered tick on the same gameDay heals stale DECEASED and flags NOT_IN_PLAY.
                val date = GameDate(200, 6, 14)
                val record = HeroDirectoryRecorder.record(
                    db.heroDirectoryDao(),
                    "c_guandu",
                    DayTickEvent(
                        date = date,
                        heroes = listOf(HeroSnapshot(HeroId("WJ10001"), "Cao Cao")),
                        deceasedHeroIds = emptySet(),
                        preBirthDeathHeroIds = setOf(HeroId("WJ1005215"), HeroId("WJ1014415")),
                    ),
                )
                assertEquals(1, record.healedStaleDeceasedCount)
                assertEquals(2, record.newlySuppressedCount)

                val after = db.heroDirectoryDao().findLatestAt("c_guandu", 74569).associateBy { it.heroId }
                assertEquals(LookupPartnerStatus.NOT_IN_PLAY, after["WJ1005215"]?.status)
                assertTrue(after["WJ1005215"]!!.preBirthDeath)
                assertEquals("Cao Kai", after["WJ1005215"]?.name)
                assertEquals(LookupPartnerStatus.NOT_IN_PLAY, after["WJ1014415"]?.status)
                assertTrue(after["WJ1014415"]!!.preBirthDeath)
                assertEquals("Cao Huan", after["WJ1014415"]?.name)
            } finally {
                db.close()
            }

            // Reload and verify history rows were preserved (not deleted) + quick_check OK.
            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                conn.prepare("PRAGMA user_version").use {
                    assertTrue(it.step())
                    assertEquals(15L, it.getLong(0))
                }
                conn.prepare("PRAGMA quick_check").use {
                    assertTrue(it.step())
                    assertEquals("ok", it.getText(0))
                }
                conn.prepare("SELECT COUNT(*) FROM hero_directory WHERE campaign_key = 'c_guandu' AND hero_id IN ('WJ1005215', 'WJ1014415')").use {
                    assertTrue(it.step())
                    assertEquals(4L, it.getLong(0), "Old history rows must be preserved, not deleted")
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
