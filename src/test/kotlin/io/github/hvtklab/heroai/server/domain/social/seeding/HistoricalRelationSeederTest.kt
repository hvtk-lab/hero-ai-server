package io.github.hvtklab.heroai.server.domain.social.seeding

import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.id.HeroId
import kotlin.test.Test
import kotlin.test.assertEquals

class HistoricalRelationSeederTest {
    private val seeder = HistoricalRelationSeeder()

    @Test
    fun seedsSwornSpouseHistoricalFriendsAndRivals() {
        val liubei = HeroSnapshot(
            heroId = HeroId("hero_liubei"),
            name = "Liu Bei",
            nativeRelations = mapOf(
                HeroId("hero_guanyu") to HeroRelationType.SWORN_SIBLING,
                HeroId("hero_gan") to HeroRelationType.SPOUSE,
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
        assertEquals(HeroRelationType.SWORN_SIBLING, sworn.type)
        assertEquals(1100, sworn.metrics.total)

        val spouse = seeded.getValue(HeroPair.of(liubei.heroId, gan.heroId))
        assertEquals(HeroRelationType.SPOUSE, spouse.type)
        assertEquals(1100, spouse.metrics.total)

        val soulmate = seeded.getValue(HeroPair.of(sunce.heroId, zhouyu.heroId))
        assertEquals(HeroRelationType.FRIEND, soulmate.type)
        assertEquals(550, soulmate.metrics.total)
        assertEquals(2, soulmate.compatibility.social)

        val oldFriend = seeded.getValue(HeroPair.of(caocao.heroId, yuanshao.heroId))
        assertEquals(HeroRelationType.FRIEND, oldFriend.type)
        assertEquals(350, oldFriend.metrics.total)
        assertEquals(2, oldFriend.compatibility.social)

        val rival = seeded.getValue(HeroPair.of(sunce.heroId, caocao.heroId))
        assertEquals(HeroRelationType.RIVAL, rival.type)
        assertEquals(-6, rival.compatibility.social)
    }

    @Test
    fun historicalAffinityDoesNotOverrideSwornOrSpouse() {
        val a = HeroSnapshot(
            heroId = HeroId("hero_a"),
            name = "A",
            nativeRelations = mapOf(HeroId("hero_b") to HeroRelationType.SWORN_SIBLING),
            historicalAffinity = mapOf(HeroId("hero_b") to 2),
        )
        val b = HeroSnapshot(heroId = HeroId("hero_b"), name = "B")

        val seeded = seeder.seed(listOf(a, b), emptyMap(), gameDay = 100).single()
        assertEquals(HeroRelationType.SWORN_SIBLING, seeded.type)
        assertEquals(0, seeded.compatibility.social)
    }
}
