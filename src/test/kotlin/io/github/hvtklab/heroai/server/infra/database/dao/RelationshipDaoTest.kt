package io.github.hvtklab.heroai.server.infra.database.dao

import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

class RelationshipDaoTest {
    @Test
    fun findActiveByHeroReturnsLatestNonRevertedNonStrangerPairsForHero() = runTest {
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
                        relationType = HeroRelationType.FRIEND,
                    ),
                    // Hero as hero_b_id (SPOUSE), superseded by a reverted snapshot on day 30
                    RelationshipEntity(
                        campaignKey = "camp_1",
                        heroAId = "hero_caocao",
                        heroBId = "hero_diaochan",
                        gameDay = 12,
                        favor = 400,
                        respect = 300,
                        relationType = HeroRelationType.SPOUSE,
                    ),
                    RelationshipEntity(
                        campaignKey = "camp_1",
                        heroAId = "hero_caocao",
                        heroBId = "hero_diaochan",
                        gameDay = 30,
                        favor = 50,
                        relationType = HeroRelationType.STRANGER,
                        isReverted = true,
                    ),
                    // Pure STRANGER pair involving hero -> must be excluded
                    RelationshipEntity(
                        campaignKey = "camp_1",
                        heroAId = "hero_diaochan",
                        heroBId = "hero_guanyu",
                        gameDay = 10,
                        favor = 40,
                        relationType = HeroRelationType.STRANGER,
                    ),
                    // Decayed from ACQUAINTANCE on day 10 to STRANGER on day 25 -> must be excluded (must not fall back to day 10)
                    RelationshipEntity(
                        campaignKey = "camp_1",
                        heroAId = "hero_diaochan",
                        heroBId = "hero_zhangfei",
                        gameDay = 10,
                        favor = 120,
                        relationType = HeroRelationType.ACQUAINTANCE,
                    ),
                    RelationshipEntity(
                        campaignKey = "camp_1",
                        heroAId = "hero_diaochan",
                        heroBId = "hero_zhangfei",
                        gameDay = 25,
                        favor = 20,
                        relationType = HeroRelationType.STRANGER,
                    ),
                    // Unrelated pair not involving hero -> must be excluded
                    RelationshipEntity(
                        campaignKey = "camp_1",
                        heroAId = "hero_liubei",
                        heroBId = "hero_guanyu",
                        gameDay = 10,
                        favor = 600,
                        relationType = HeroRelationType.SWORN_SIBLING,
                    ),
                    // Different campaign -> must be excluded
                    RelationshipEntity(
                        campaignKey = "camp_2",
                        heroAId = "hero_diaochan",
                        heroBId = "hero_sunce",
                        gameDay = 10,
                        favor = 500,
                        relationType = HeroRelationType.LOVER,
                    ),
                ),
            )

            val results = dao.findActiveByHero("camp_1", "hero_diaochan")
            assertEquals(
                listOf(
                    "hero_caocao" to "hero_diaochan",
                    "hero_diaochan" to "hero_lubu",
                ),
                results.map { it.heroAId to it.heroBId },
            )
            assertEquals(listOf(HeroRelationType.SPOUSE, HeroRelationType.FRIEND), results.map { it.relationType })
            assertEquals(listOf(12, 10), results.map { it.gameDay })
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
