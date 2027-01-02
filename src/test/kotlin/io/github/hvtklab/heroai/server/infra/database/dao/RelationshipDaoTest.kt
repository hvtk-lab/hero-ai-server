package io.github.hvtklab.heroai.server.infra.database.dao

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

class RelationshipDaoTest {
    @Test
    fun findActiveByHeroReturnsLatestMeasuredPairsAtCutoffIncludingNeutral() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-relationship-dao-test").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)

        try {
            val dao = db.relationshipDao()
            dao.upsertAll(
                listOf(
                    // Hero as hero_a_id (FRIEND)
                    RelationshipEntity(
                        campaignKey = "camp_1",
                        heroAId = "hero_diaochan",
                        heroBId = "hero_lubu",
                        gameDay = 10,
                        favor = 200,
                        respect = 150,
                        favorBToA = 200,
                        respectBToA = 150,
                        stageAToB = RelationStage.FRIEND,
                        stageBToA = RelationStage.FRIEND,
                    ),
                    // Hero as hero_b_id (SPOUSE), superseded by a reverted snapshot on day 30
                    RelationshipEntity(
                        campaignKey = "camp_1",
                        heroAId = "hero_caocao",
                        heroBId = "hero_diaochan",
                        gameDay = 12,
                        favor = 400,
                        respect = 300,
                        favorBToA = 400,
                        respectBToA = 300,
                        stageAToB = RelationStage.COUPLE,
                        stageBToA = RelationStage.COUPLE,
                    ),
                    RelationshipEntity(
                        campaignKey = "camp_1",
                        heroAId = "hero_caocao",
                        heroBId = "hero_diaochan",
                        gameDay = 30,
                        favor = 50,
                        isReverted = true,
                    ),
                    // A neutral score remains available for structural Lookup rows.
                    RelationshipEntity(
                        campaignKey = "camp_1",
                        heroAId = "hero_diaochan",
                        heroBId = "hero_guanyu",
                        gameDay = 10,
                        favor = 40,
                    ),
                    // Decayed from ACQUAINTED on day 10 to a neutral score on day 25.
                    RelationshipEntity(
                        campaignKey = "camp_1",
                        heroAId = "hero_diaochan",
                        heroBId = "hero_zhangfei",
                        gameDay = 10,
                        favor = 120,
                        favorBToA = 120,
                    ),
                    RelationshipEntity(
                        campaignKey = "camp_1",
                        heroAId = "hero_diaochan",
                        heroBId = "hero_zhangfei",
                        gameDay = 25,
                        favor = 20,
                        favorBToA = 20,
                    ),
                    // Unrelated pair not involving hero -> must be excluded
                    RelationshipEntity(
                        campaignKey = "camp_1",
                        heroAId = "hero_liubei",
                        heroBId = "hero_guanyu",
                        gameDay = 10,
                        favor = 600,
                        stageAToB = RelationStage.BROTHER,
                        stageBToA = RelationStage.BROTHER,
                    ),
                    // Different campaign -> must be excluded
                    RelationshipEntity(
                        campaignKey = "camp_2",
                        heroAId = "hero_diaochan",
                        heroBId = "hero_sunce",
                        gameDay = 10,
                        favor = 500,
                        stageAToB = RelationStage.LOVER,
                        stageBToA = RelationStage.LOVER,
                    ),
                ),
            )

            val results = dao.findActiveByHero("camp_1", "hero_diaochan", cutoffDay = 25)
            assertEquals(
                listOf(
                    "hero_caocao" to "hero_diaochan",
                    "hero_diaochan" to "hero_lubu",
                    "hero_diaochan" to "hero_guanyu",
                    "hero_diaochan" to "hero_zhangfei",
                ),
                results.map { it.heroAId to it.heroBId },
            )
            assertEquals(listOf(RelationStage.COUPLE, RelationStage.FRIEND, RelationStage.NONE, RelationStage.NONE), results.map { it.stageAToB })
            assertEquals(listOf(12, 10, 10, 25), results.map { it.gameDay })
            assertEquals(120, dao.findActiveByHero("camp_1", "hero_diaochan", cutoffDay = 24)
                .single { it.heroBId == "hero_zhangfei" }.totalRelationPoints)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun migration7To8ConvertsLegacyRelationTypeToDirectedThreeAxisAndResetsHistoricalSeeded() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-v7-to-v8-test").toFile()
        val dbFile = File(tempDir, "memory.db")

        // Initialize full schema (Room creates tables lazily on first query), then replace `relationships` with exact v7 DDL.
        val initDb = openHeroAiDatabase(dbFile.absolutePath)
        try {
            initDb.campaignDao().findByKey("init")
        } finally {
            initDb.close()
        }

        val conn = BundledSQLiteDriver().open(dbFile.absolutePath)
        try {
            conn.execSQL("DROP TABLE relationships")
            conn.execSQL(
                """CREATE TABLE relationships (
                    campaign_key TEXT NOT NULL, hero_a_id TEXT NOT NULL, hero_b_id TEXT NOT NULL, game_day INTEGER NOT NULL,
                    favor INTEGER NOT NULL, respect INTEGER NOT NULL, gratitude INTEGER NOT NULL, approval INTEGER NOT NULL,
                    battle_compat INTEGER NOT NULL, social_compat INTEGER NOT NULL, relation_type TEXT NOT NULL,
                    last_interaction_day INTEGER NOT NULL, cooldown_until_month_index INTEGER NOT NULL, is_reverted INTEGER NOT NULL,
                    PRIMARY KEY(campaign_key, hero_a_id, hero_b_id, game_day)
                )""",
            )
            conn.execSQL("CREATE INDEX index_relationships_campaign_key_is_reverted_game_day ON relationships (campaign_key, is_reverted, game_day)")
            conn.execSQL("CREATE INDEX index_relationships_campaign_key_hero_a_id_hero_b_id_is_reverted_game_day ON relationships (campaign_key, hero_a_id, hero_b_id, is_reverted, game_day)")

            conn.execSQL("INSERT INTO campaigns VALUES ('camp_v7', 'WJ10028', 'S10202', 'Lu Su', 172, NULL, 195, 6, 1, 72700, 72695, 2345, 1)")
            conn.execSQL("INSERT INTO relationships VALUES ('camp_v7', 'WJ10028', 'WJ10039', 72700, 521, 300, 200, 300, 0, 4, 'BELOVED', 72700, 0, 0)")
            conn.execSQL("INSERT INTO relationships VALUES ('camp_v7', 'WJ_A', 'WJ_B', 72700, 700, 200, 100, 100, 6, 4, 'FRIEND', 72700, 0, 0)")
            conn.execSQL("INSERT INTO relationships VALUES ('camp_v7', 'WJ_SUNCE', 'WJ_HUANGZU', 72700, 0, 0, 0, 0, 0, -6, 'HOSTILE', 72700, 0, 0)")
            io.github.hvtklab.heroai.server.infra.database.downgradeV13TablesToVersion(conn, targetVersion = 7, restoreRelationshipsSpecialRole = false)
            conn.execSQL("PRAGMA user_version = 7")
        } finally {
            conn.close()
        }

        val db = openHeroAiDatabase(dbFile.absolutePath)
        try {
            val campaign = db.campaignDao().findByKey("camp_v7")!!
            assertFalse(campaign.historicalSeeded, "Migration v7->v8 must reset historical_seeded so outgoingLevels backfill runs")

            val beloved = db.relationshipDao().findActivePair("camp_v7", "WJ10028", "WJ10039")!!
            assertEquals(RelationStage.GIRLFRIEND, beloved.stageAToB)
            assertEquals(RelationStage.GIRLFRIEND, beloved.stageBToA)
            assertEquals(521, beloved.favor)
            assertEquals(521, beloved.favorBToA)
            val migratedBond = db.socialBondDao().findByPair("camp_v7", "WJ10028", "WJ10039").single()
            assertEquals(BondType.BELOVED, migratedBond.bondType)
            assertEquals(SocialBondStatus.UNVERIFIED, migratedBond.status)
            assertEquals(SocialBondSource.LEGACY, migratedBond.source)

            val bestFriend = db.relationshipDao().findActivePair("camp_v7", "WJ_A", "WJ_B")!!
            assertEquals(RelationStage.BEST_FRIEND, bestFriend.stageAToB)
            assertEquals(1100, bestFriend.totalRelationPointsBToA)

            val legacyHostile = db.relationshipDao().findActivePair("camp_v7", "WJ_SUNCE", "WJ_HUANGZU")!!
            assertEquals(RelationStage.NONE, legacyHostile.stageAToB)
            assertEquals(0, legacyHostile.totalRelationPoints)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
