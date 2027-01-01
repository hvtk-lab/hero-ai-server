package io.github.hvtklab.heroai.server.domain.social.seeding

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerMetrics
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerRelationship
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationLevel
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HistoricalRelationSeederTest {
    private val seeder = HistoricalRelationSeeder()

    @Test
    fun seedsSwornSpouseHistoricalFriendsAndRivals() {
        val liubei = HeroSnapshot(
            heroId = HeroId("hero_liubei"),
            name = "Liu Bei",
            nativeSocial = NativeSocialSnapshot(
                bonds = NativeBondSnapshot(
                    sworn = setOf(HeroId("hero_guanyu")),
                    spouse = setOf(HeroId("hero_gan")),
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
        assertEquals(BondType.SWORN_BOND, sworn.bond)
        assertEquals(1100, sworn.aToB.total)
        assertEquals(1100, sworn.bToA.total)

        val spouse = seeded.getValue(HeroPair.of(liubei.heroId, gan.heroId))
        assertEquals(BondType.SPOUSE, spouse.bond)
        assertEquals(1100, spouse.aToB.total)
        assertEquals(1100, spouse.bToA.total)

        val soulmate = seeded.getValue(HeroPair.of(sunce.heroId, zhouyu.heroId))
        assertNull(soulmate.bond)
        assertEquals(550, soulmate.stanceOf(sunce.heroId).total)
        assertEquals(RelationStage.FRIEND, soulmate.stanceOf(sunce.heroId).stage)
        assertEquals(0, soulmate.stanceOf(zhouyu.heroId).total) // never synthesizes reverse direction
        assertEquals(2, soulmate.compatibility.social)

        val oldFriend = seeded.getValue(HeroPair.of(caocao.heroId, yuanshao.heroId))
        assertEquals(350, oldFriend.stanceOf(caocao.heroId).total)
        assertEquals(RelationStage.FRIEND, oldFriend.stanceOf(caocao.heroId).stage)
        assertEquals(2, oldFriend.compatibility.social)

        val rival = seeded.getValue(HeroPair.of(sunce.heroId, caocao.heroId))
        assertTrue(rival.stanceOf(sunce.heroId).isHostile)
        assertEquals(RelationLevel.ANTAGONISTIC, rival.stanceOf(sunce.heroId).level)
        assertEquals(-6, rival.compatibility.social)
    }

    @Test
    fun historicalAffinityDoesNotOverrideSwornOrSpouse() {
        val a = HeroSnapshot(
            heroId = HeroId("hero_a"),
            name = "A",
            nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(HeroId("hero_b")))),
            historicalAffinity = mapOf(HeroId("hero_b") to 2),
        )
        val b = HeroSnapshot(heroId = HeroId("hero_b"), name = "B")

        val seeded = seeder.seed(listOf(a, b), emptyMap(), gameDay = 100).single()
        assertEquals(BondType.SWORN_BOND, seeded.bond)
        assertEquals(0, seeded.compatibility.social)
    }

    @Test
    fun seedsDirectedOutgoingLevelsAsymmetricallyWithoutSynthesizingReverse() {
        val sunce = HeroSnapshot(
            heroId = HeroId("WJ_SUNCE"),
            name = "Sun Ce",
            gender = HeroGender.MALE,
            nativeSocial = NativeSocialSnapshot(
                outgoingLevels = mapOf(HeroId("WJ_HUANGZU") to NativeRelationLevel(RelationLevel.BLOOD_FEUD)),
            ),
        )
        val huangzu = HeroSnapshot(
            heroId = HeroId("WJ_HUANGZU"),
            name = "Huang Zu",
            gender = HeroGender.MALE,
            nativeSocial = NativeSocialSnapshot(outgoingLevels = emptyMap()),
        )
        val chengong = HeroSnapshot(
            heroId = HeroId("WJ_CHENGONG"),
            name = "Chen Gong",
            gender = HeroGender.MALE,
            nativeSocial = NativeSocialSnapshot(
                outgoingLevels = mapOf(HeroId("WJ_GAOSHUN") to NativeRelationLevel(RelationLevel.AT_ODDS)),
            ),
        )
        val gaoshun = HeroSnapshot(
            heroId = HeroId("WJ_GAOSHUN"),
            name = "Gao Shun",
            gender = HeroGender.MALE,
            traits = listOf("Appreciate"),
            nativeSocial = NativeSocialSnapshot(
                outgoingLevels = mapOf(HeroId("WJ_CHENGONG") to NativeRelationLevel(RelationLevel.FRIEND)),
            ),
        )

        val seeded = seeder.seed(listOf(sunce, huangzu, chengong, gaoshun), emptyMap(), gameDay = 200)
            .associateBy { it.pair }

        // Sun Ce -> Huang Zu is BLOOD_FEUD (-6), Huang Zu -> Sun Ce stays untouched (0, UNACQUAINTED)
        val feud = seeded.getValue(HeroPair.of(sunce.heroId, huangzu.heroId))
        assertEquals(RelationLevel.BLOOD_FEUD, feud.stanceOf(sunce.heroId).level)
        assertEquals(-950, feud.stanceOf(sunce.heroId).total)
        assertEquals(RelationLevel.UNACQUAINTED, feud.stanceOf(huangzu.heroId).level)
        assertEquals(0, feud.stanceOf(huangzu.heroId).total)
        assertEquals(-6, feud.compatibility.social)

        // Chen Gong -> Gao Shun is AT_ODDS (-1), Gao Shun -> Chen Gong is FRIEND (+2)
        val asym = seeded.getValue(HeroPair.of(chengong.heroId, gaoshun.heroId))
        assertEquals(RelationLevel.AT_ODDS, asym.stanceOf(chengong.heroId).level)
        assertEquals(-80, asym.stanceOf(chengong.heroId).total)
        assertEquals(RelationLevel.FRIEND, asym.stanceOf(gaoshun.heroId).level)
        assertEquals(350, asym.stanceOf(gaoshun.heroId).total)
        assertEquals(RelationStage.FRIEND, asym.stanceOf(gaoshun.heroId).stage)
        // One-sided mild negative with positive reverse uses gentler social compat penalty (-2)
        assertEquals(-2, asym.compatibility.social)

        // Re-seeding is idempotent and preserves simulated progress
        val progressed = asym.withStance(
            chengong.heroId,
            asym.stanceOf(chengong.heroId).copy(metrics = RelationMetrics(favor = 50)),
        )
        val reseeded = seeder.seed(
            listOf(sunce, huangzu, chengong, gaoshun),
            seeded + (asym.pair to progressed),
            gameDay = 210,
        ).associateBy { it.pair }
        assertNull(reseeded[asym.pair]) // unchanged because both directions are already populated
    }

    @Test
    fun seedsHostileNativeRelationsAndDistinguishesNegativePlayerScores() {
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
        assertEquals(RelationLevel.GRUDGE, npcHostile.stanceOf(caocao.heroId).level)
        assertTrue(npcHostile.stanceOf(caocao.heroId).total <= -150)
        assertEquals(-3, npcHostile.compatibility.social)

        val playerBonds = nativePlayerBonds(listOf(caocao, zhangyan), player, seeded)
            .associateBy { it.pair }
        val caoBond = playerBonds.getValue(HeroPair.of(player, caocao.heroId))
        assertNull(caoBond.bond)
        assertEquals(RelationStage.NONE, caoBond.aToB.stage)
        assertEquals(-193, caoBond.metrics.total)
        assertEquals(-2, caoBond.level)

        val zhangBond = playerBonds.getValue(HeroPair.of(player, zhangyan.heroId))
        assertNull(zhangBond.bond)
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
            pair to Relationship(pair = pair, bond = BondType.LOVER, metrics = RelationMetrics(favor = 1200)),
        )
        val updated = nativePlayerBonds(listOf(lover), player, existing)
        assertTrue(updated.isEmpty())
    }

    @Test
    fun nativeFirstPlayerReconciliationRespectsPendingBondGuardAndDeceasedSeederSkip() {
        val player = HeroId("WJ10028")
        val npc = HeroId("WJ10039")
        val deadSpouse = HeroId("WJ10038")
        val pair = HeroPair.of(player, npc)

        // 1. Seeder skips active SPOUSE when partner is explicitly deceased (deceasedHeroIds).
        val widow = HeroSnapshot(
            heroId = npc,
            name = "Wu Guotai",
            nativeSocial = NativeSocialSnapshot(
                bonds = NativeBondSnapshot(spouse = setOf(deadSpouse)),
            ),
        )
        assertTrue(seeder.seed(listOf(widow), emptyMap(), gameDay = 100, deceasedHeroIds = setOf(deadSpouse)).isEmpty())

        // 2. Complete native observation showing FRIEND (no bond) reconciles persisted SPOUSE down to null bond + FRIEND stage,
        //    unless pair is guarded by an unacked SetRelationCommand (pendingBondPairs).
        val divorcedSnapshot = HeroSnapshot(
            heroId = npc,
            name = "Wu Guotai",
            nativeSocial = NativeSocialSnapshot(
                playerRelationship = NativePlayerRelationship(
                    NativeRelationStage(RelationStage.FRIEND),
                    NativeRelationLevel(RelationLevel.FRIEND),
                    NativePlayerMetrics(500, 0, 0, 0),
                    500,
                ),
                bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = emptySet()),
            ),
        )
        val existing = mapOf(pair to Relationship(pair = pair, bond = BondType.SPOUSE, metrics = RelationMetrics(favor = 500)))

        val guarded = nativePlayerBonds(
            listOf(divorcedSnapshot),
            player,
            existing,
            pendingBondPairs = setOf(pair),
        )
        assertTrue(guarded.isEmpty())

        val reconciled = nativePlayerBonds(listOf(divorcedSnapshot), player, existing).single()
        assertNull(reconciled.bond)
        assertEquals(RelationStage.FRIEND, reconciled.aToB.stage)

        // 3. Stage GIRLFRIEND upgrades/aligns LOVER to BELOVED.
        val belovedSnapshot = divorcedSnapshot.copy(
            nativeSocial = NativeSocialSnapshot(
                playerRelationship = NativePlayerRelationship(
                    NativeRelationStage(RelationStage.GIRLFRIEND),
                    NativeRelationLevel(RelationLevel.BONDED),
                    NativePlayerMetrics(900, 0, 0, 0),
                    900,
                ),
                bonds = NativeBondSnapshot(romance = mapOf(player to BondType.BELOVED)),
            ),
        )
        val aligned = nativePlayerBonds(
            listOf(belovedSnapshot),
            player,
            mapOf(pair to Relationship(pair = pair, bond = BondType.LOVER, metrics = RelationMetrics(favor = 900))),
        ).single()
        assertEquals(BondType.BELOVED, aligned.bond)
        assertEquals(RelationStage.GIRLFRIEND, aligned.aToB.stage)
    }

    @Test
    fun rosterOrderDoesNotAlterSeededRelationshipAndNeverWritesBloodLabels() {
        val father = HeroSnapshot(
            heroId = HeroId("h_father"),
            name = "Father",
            nativeSocial = NativeSocialSnapshot(
                bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = emptySet()),
            ),
        )
        val child = HeroSnapshot(
            heroId = HeroId("h_child"),
            name = "Child",
            nativeSocial = NativeSocialSnapshot(
                bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = emptySet()),
            ),
        )
        val orderAB = seeder.seed(listOf(father, child), emptyMap(), gameDay = 100)
        val orderBA = seeder.seed(listOf(child, father), emptyMap(), gameDay = 100)
        assertEquals(orderAB, orderBA)
        assertTrue(orderAB.isEmpty())

        val spouseA = HeroSnapshot(
            heroId = HeroId("h_a"),
            name = "A",
            nativeSocial = NativeSocialSnapshot(
                bonds = NativeBondSnapshot(sworn = setOf(HeroId("h_b")), spouse = setOf(HeroId("h_b"))),
            ),
        )
        val spouseB = HeroSnapshot(
            heroId = HeroId("h_b"),
            name = "B",
            nativeSocial = NativeSocialSnapshot(
                bonds = NativeBondSnapshot(sworn = setOf(HeroId("h_a"))),
            ),
        )
        val first = seeder.seed(listOf(spouseA, spouseB), emptyMap(), gameDay = 100)
        val second = seeder.seed(listOf(spouseB, spouseA), emptyMap(), gameDay = 100)
        assertEquals(first, second)
        assertEquals(BondType.SPOUSE, first.single().bond)
    }
}
