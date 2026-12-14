package io.github.hvtklab.heroai.server.domain.social.feature.interaction

import io.github.hvtklab.heroai.contract.bridge.event.DayTickEvent
import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.bridge.event.HeroStats
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ProvinceId
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityCalculator
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DailySocialBalanceTest {
    @Test
    fun combinedFactionCityAndBattleCompatFavorComradesWhileKeepingOutsidersReachable() {
        val processor = DailySocialProcessor(random = Random(2026))
        val prov = ProvinceId("prov_xu")
        val cityHome = CityId("city_xiapi")
        val cityOther = CityId("city_xiaopei")
        val factionShu = FactionId("shu")
        val factionWei = FactionId("wei")

        val anchor = HeroSnapshot(
            heroId = HeroId("hero_anchor"),
            name = "Anchor",
            factionId = factionShu,
            cityId = cityHome,
            provinceId = prov,
            stats = HeroStats(valor = 90),
        )
        val comrade = HeroSnapshot(
            heroId = HeroId("hero_comrade"),
            name = "Comrade",
            factionId = factionShu,
            cityId = cityHome,
            provinceId = prov,
            stats = HeroStats(intelligence = 90),
            isCivil = true,
        )
        val sameFactionStranger = HeroSnapshot(
            heroId = HeroId("hero_ally"),
            name = "Ally",
            factionId = factionShu,
            cityId = cityOther,
            provinceId = prov,
            stats = HeroStats(valor = 75),
        )
        val outsider = HeroSnapshot(
            heroId = HeroId("hero_outsider"),
            name = "Outsider",
            factionId = factionWei,
            cityId = cityOther,
            provinceId = prov,
            stats = HeroStats(valor = 75),
        )

        val comradePair = HeroPair.of(anchor.heroId, comrade.heroId)
        val existing = mapOf(
            comradePair to Relationship(
                pair = comradePair,
                type = HeroRelationType.CLOSE_FRIEND,
                metrics = RelationMetrics(favor = 600),
                compatibility = DynamicCompatibility(
                    battle = DynamicCompatibility.MAX_BATTLE, // +18 (3x MAX_SOCIAL)
                    social = DynamicCompatibility.MAX_SOCIAL, // +6
                ),
            ),
        )

        val trials = 1_000
        val counts = mutableMapOf<HeroId, Int>()
        val peers = listOf(comrade, sameFactionStranger, outsider)

        repeat(trials) { idx ->
            val outcomes = processor.process(
                event = DayTickEvent(
                    date = GameDate(190, 2, (idx % 28) + 1),
                    heroes = listOf(anchor) + peers,
                ),
                existingRelationships = existing,
            )
            for (outcome in outcomes) {
                val pair = outcome.updated.pair
                if (pair.heroA == anchor.heroId || pair.heroB == anchor.heroId) {
                    val partner = if (pair.heroA == anchor.heroId) pair.heroB else pair.heroA
                    counts[partner] = (counts[partner] ?: 0) + 1
                }
            }
        }

        val comradePicks = counts[comrade.heroId] ?: 0
        val allyPicks = counts[sameFactionStranger.heroId] ?: 0
        val outsiderPicks = counts[outsider.heroId] ?: 0

        // Battle-bonded same-city comrade is picked most often, yet outsiders remain reachable (> 5%)
        assertTrue(comradePicks > allyPicks, "Expected comrade ($comradePicks) > ally ($allyPicks)")
        assertTrue(allyPicks > outsiderPicks, "Expected ally ($allyPicks) > outsider ($outsiderPicks)")
        assertTrue(outsiderPicks >= 50, "Expected outsider still reachable (>= 50 picks), got $outsiderPicks")
    }

    @Test
    fun maxBattleCompatOutweighsMildClashesAndTraitsWithoutErasingExtremeEnemies() {
        val processor = DailySocialProcessor(random = Random(7))

        val hotA = HeroSnapshot(
            heroId = HeroId("hero_a"),
            name = "A",
            stats = HeroStats(valor = 80),
            traits = listOf("LikeWine", "Proud"),
        )
        val hotB = HeroSnapshot(
            heroId = HeroId("hero_b"),
            name = "B",
            stats = HeroStats(valor = 80),
            traits = listOf("HateWine", "HotTempered"),
        )
        val pair = HeroPair.of(hotA.heroId, hotB.heroId)

        // Base compat: SameTrack (+12) + WineClash (-12) = 0; without battle compat, argue = 12 + 4 + 4 = 20%
        val baseCompat = CompatibilityCalculator.evaluate(hotA, hotB).score
        assertEquals(0, baseCompat)

        val freshRel = Relationship(pair = pair)
        val battleBondedRel = Relationship(
            pair = pair,
            compatibility = DynamicCompatibility(battle = DynamicCompatibility.MAX_BATTLE),
        )

        val freshArgue = processor.computeArgueChance(hotA, hotB, freshRel, totalCompat = baseCompat)
        val bondedArgue = processor.computeArgueChance(
            hotA,
            hotB,
            battleBondedRel,
            totalCompat = baseCompat + battleBondedRel.compatibility.total,
        )

        assertEquals(20, freshArgue)
        assertEquals(16, bondedArgue) // totalCompat=18 -> base 8% + proud(+4) + hotTempered(+4) = 16%
        assertTrue(bondedArgue < freshArgue)
        assertTrue(bondedArgue >= SocialInteractionResolver.MIN_ARGUE_CHANCE_PERCENT)

        // Extreme clash (-46 base) even with MAX_BATTLE (+18) => -28 totalCompat -> still hits 50% cap
        val extremeArgue = processor.computeArgueChance(
            hotA,
            hotB,
            battleBondedRel,
            totalCompat = -46 + DynamicCompatibility.MAX_BATTLE,
        )
        assertEquals(SocialInteractionResolver.MAX_ARGUE_CHANCE_PERCENT, extremeArgue)
    }
}
