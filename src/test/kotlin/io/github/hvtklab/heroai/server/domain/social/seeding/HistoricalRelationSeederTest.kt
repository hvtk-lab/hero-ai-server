package io.github.hvtklab.heroai.server.domain.social.seeding

import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerMetrics
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerRelationship
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationLevel
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.model.RelationType
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.test.Test
import kotlin.test.assertEquals

class HistoricalRelationSeederTest {
    private val seeder = HistoricalRelationSeeder()

    @Test
    fun seedsSwornSpouseHistoricalFriendsAndRivals() {
        val liubei = HeroSnapshot(
            heroId = HeroId("hero_liubei"),
            name = "Liu Bei",
            nativeSocial = NativeSocialSnapshot(
                specialRelations = mapOf(
                    HeroId("hero_guanyu") to SpecialRelationType.SWORN_BOND,
                    HeroId("hero_gan") to SpecialRelationType.SPOUSE,
                ),
            ),
        )
        val guanyu = HeroSnapshot(heroId = HeroId("hero_guanyu"), name = "Guan Yu")
        val gan = HeroSnapshot(heroId = HeroId("hero_gan"), name = "Lady Gan")
        val sunce = HeroSnapshot(
            heroId = HeroId("hero_sunce"),
            name = "Sun Ce",
            historicalAffinity = mapOf(
                HeroId("hero_zhouyu") to 8,
                HeroId("hero_caocao") to 2,
            ),
        )
        val zhouyu = HeroSnapshot(heroId = HeroId("hero_zhouyu"), name = "Zhou Yu")
        val caocao = HeroSnapshot(
            heroId = HeroId("hero_caocao"),
            name = "Cao Cao",
            historicalAffinity = mapOf(HeroId("hero_yuanshao") to 6),
        )
        val yuanshao = HeroSnapshot(heroId = HeroId("hero_yuanshao"), name = "Yuan Shao")

        val seeded = seeder.seed(
            heroes = listOf(liubei, guanyu, gan, sunce, zhouyu, caocao, yuanshao),
            existingRelationships = emptyMap(),
            gameDay = 500,
        ).associateBy { it.pair }

        val sworn = seeded.getValue(HeroPair.of(liubei.heroId, guanyu.heroId))
        assertEquals(RelationType.SWORN_BOND, sworn.type)
        assertEquals(1100, sworn.metrics.total)

        val spouse = seeded.getValue(HeroPair.of(liubei.heroId, gan.heroId))
        assertEquals(RelationType.SPOUSE, spouse.type)
        assertEquals(1100, spouse.metrics.total)

        val soulmate = seeded.getValue(HeroPair.of(sunce.heroId, zhouyu.heroId))
        assertEquals(RelationType.FRIEND, soulmate.type)
        assertEquals(550, soulmate.metrics.total)
        assertEquals(2, soulmate.compatibility.social)

        val oldFriend = seeded.getValue(HeroPair.of(caocao.heroId, yuanshao.heroId))
        assertEquals(RelationType.FRIEND, oldFriend.type)
        assertEquals(350, oldFriend.metrics.total)
        assertEquals(2, oldFriend.compatibility.social)

        val rival = seeded.getValue(HeroPair.of(sunce.heroId, caocao.heroId))
        assertEquals(RelationType.HOSTILE, rival.type)
        assertEquals(-6, rival.compatibility.social)
    }

    @Test
    fun historicalAffinityDoesNotOverrideSwornOrSpouse() {
        val a = HeroSnapshot(
            heroId = HeroId("hero_a"),
            name = "A",
            nativeSocial = NativeSocialSnapshot(specialRelations = mapOf(HeroId("hero_b") to SpecialRelationType.SWORN_BOND)),
            historicalAffinity = mapOf(HeroId("hero_b") to 2),
        )
        val b = HeroSnapshot(heroId = HeroId("hero_b"), name = "B")

        val seeded = seeder.seed(listOf(a, b), emptyMap(), gameDay = 100).single()
        assertEquals(RelationType.SWORN_BOND, seeded.type)
        assertEquals(0, seeded.compatibility.social)
    }

    @Test
    fun seedsHostileNativeRelationsAndDistinguishesHostileFromStrangerOnNegativePlayerScores() {
        val player = HeroId("hero_player")
        val caocao = HeroSnapshot(
            heroId = HeroId("hero_caocao"),
            name = "Cao Cao",
            nativePlayerMetrics = RelationMetrics(favor = -193),
            nativeSocial = NativeSocialSnapshot(
                playerRelationship = NativePlayerRelationship(
                    NativeRelationStage(RelationStage.NONE),
                    NativeRelationLevel(RelationLevel.GRUDGE),
                    NativePlayerMetrics(-193, 0, 0, 0),
                    -193,
                ),
                outgoingLevels = mapOf(HeroId("hero_dongzhuo") to NativeRelationLevel(RelationLevel.GRUDGE)),
            ),
            historicalAffinity = mapOf(HeroId("hero_dongzhuo") to 8),
        )
        val dongzhuo = HeroSnapshot(heroId = HeroId("hero_dongzhuo"), name = "Dong Zhuo")
        val zhangyan = HeroSnapshot(
            heroId = HeroId("hero_zhangyan"),
            name = "Zhang Yan",
            nativePlayerMetrics = RelationMetrics(favor = -160),
        )

        val seeded = seeder.seed(listOf(caocao, dongzhuo, zhangyan), emptyMap(), gameDay = 100)
            .associateBy { it.pair }
        val npcHostile = seeded.getValue(HeroPair.of(caocao.heroId, dongzhuo.heroId))
        assertEquals(RelationType.HOSTILE, npcHostile.type)
        assertEquals(-6, npcHostile.compatibility.social)

        val playerBonds = nativePlayerBonds(listOf(caocao, zhangyan), player, seeded)
            .associateBy { it.pair }
        val caoBond = playerBonds.getValue(HeroPair.of(player, caocao.heroId))
        assertEquals(RelationType.HOSTILE, caoBond.type)
        assertEquals(-193, caoBond.metrics.total)
        assertEquals(-2, caoBond.level)

        val zhangBond = playerBonds.getValue(HeroPair.of(player, zhangyan.heroId))
        assertEquals(RelationType.STRANGER, zhangBond.type)
        assertEquals(-160, zhangBond.metrics.total)
        assertEquals(-2, zhangBond.level)
    }

    @Test
    fun nativeSwornBondDoesNotOverwriteExistingLover() {
        val player = HeroId("hero_player")
        val lover = HeroSnapshot(
            heroId = HeroId("hero_lover"),
            name = "Lover",
            nativeSocial = NativeSocialSnapshot(
                playerRelationship = NativePlayerRelationship(
                    NativeRelationStage(RelationStage.BROTHER),
                    NativeRelationLevel(RelationLevel.BONDED),
                    NativePlayerMetrics(1200, 0, 0, 0),
                    1200,
                ),
            ),
            nativePlayerMetrics = RelationMetrics(favor = 1200),
        )
        val pair = HeroPair.of(player, lover.heroId)
        val existing = mapOf(
            pair to Relationship(pair = pair, type = RelationType.LOVER, metrics = RelationMetrics(favor = 1200)),
        )
        val updated = nativePlayerBonds(listOf(lover), player, existing)
        kotlin.test.assertTrue(updated.isEmpty())
    }
}
