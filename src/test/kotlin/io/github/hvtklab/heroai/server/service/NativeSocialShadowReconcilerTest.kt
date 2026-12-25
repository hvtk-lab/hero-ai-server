package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.RelationType
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerMetrics
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerRelationship
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationLevel
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeSocialShadowReconcilerTest {
    private val player = HeroId("WJ10028")
    private val wuGuotai = HeroId("WJ10039")
    private val wuYi = HeroId("WJ11001")
    private val sunJianDead = HeroId("WJ10038")
    private val zhouYu = HeroId("WJ10022")
    private val date = GameDate(195, 5, 27)

    @Test
    fun detectsDeadSpouseAndAbsentSpecialRelationsWithoutFlaggingUnavailableMaps() {
        val tick = DayTickEvent(
            date = date,
            heroes = listOf(
                HeroSnapshot(player, "Lu Su", nativeSocial = NativeSocialSnapshot(specialRelations = emptyMap())),
                HeroSnapshot(wuGuotai, "Wu Guotai", nativeSocial = NativeSocialSnapshot(specialRelations = emptyMap())),
                HeroSnapshot(wuYi, "Wu Yi", nativeSocial = NativeSocialSnapshot(specialRelations = null)),
                HeroSnapshot(zhouYu, "Zhou Yu", nativeSocial = NativeSocialSnapshot(specialRelations = emptyMap())),
            ),
        )
        val existing = mapOf(
            HeroPair.of(sunJianDead, wuGuotai) to Relationship(HeroPair.of(sunJianDead, wuGuotai), RelationType.SPOUSE),
            HeroPair.of(sunJianDead, wuYi) to Relationship(HeroPair.of(sunJianDead, wuYi), RelationType.SPOUSE),
            HeroPair.of(player, zhouYu) to Relationship(HeroPair.of(player, zhouYu), RelationType.SWORN_BOND),
        )
        val lines = mutableListOf<String>()
        tick.reconcileNativeSocialShadow(player, existing, includesNpcPairs = true) { lines.add(it) }

        val summary = lines.last().split(' ')
        assertTrue("scope=all" in summary, lines.joinToString("\n"))
        assertTrue("staleSpouseDead=1" in summary, lines.joinToString("\n"))
        assertTrue("staleSwornAbsent=1" in summary, lines.joinToString("\n"))
        assertTrue("staleSpouseAbsent=0" in summary)
        // wuYi has unavailable (null) specialRelations, so her dead spouse must NOT be flagged.
        assertFalse(lines.any { "owner=WJ11001" in it }, lines.joinToString("\n"))
        assertTrue(lines.any { "kind=stale_spouse_dead" in it && "owner=WJ10039" in it && "partner=WJ10038" in it })
        // Never leak display names into shadow logs.
        assertFalse(lines.any { "Wu Guotai" in it || "Zhou Yu" in it || "Lu Su" in it })
    }

    @Test
    fun detectsNativeDeadSpouseKeptInRuntimeSpecialRelations() {
        val tick = DayTickEvent(
            date = date,
            heroes = listOf(
                HeroSnapshot(player, "Lu Su", nativeSocial = NativeSocialSnapshot(specialRelations = emptyMap())),
                HeroSnapshot(
                    wuGuotai,
                    "Wu Guotai",
                    nativeSocial = NativeSocialSnapshot(specialRelations = mapOf(sunJianDead to SpecialRelationType.SPOUSE)),
                ),
                HeroSnapshot(
                    wuYi,
                    "Wu Yi",
                    nativeSocial = NativeSocialSnapshot(specialRelations = mapOf(sunJianDead to SpecialRelationType.SPOUSE)),
                ),
            ),
        )
        val existing = mapOf(
            HeroPair.of(sunJianDead, wuGuotai) to Relationship(HeroPair.of(sunJianDead, wuGuotai), RelationType.SPOUSE),
            HeroPair.of(sunJianDead, wuYi) to Relationship(HeroPair.of(sunJianDead, wuYi), RelationType.SPOUSE),
        )
        val lines = mutableListOf<String>()
        tick.reconcileNativeSocialShadow(player, existing, includesNpcPairs = true) { lines.add(it) }

        val summary = lines.last().split(' ')
        assertTrue("staleSpouseDead=0" in summary, lines.joinToString("\n"))
        assertTrue("nativeDeadSpouse=2" in summary, lines.joinToString("\n"))
        assertTrue(lines.any { "kind=native_dead_spouse" in it && "owner=WJ10039" in it && "partner=WJ10038" in it })
        assertTrue(lines.any { "kind=native_dead_spouse" in it && "owner=WJ11001" in it && "partner=WJ10038" in it })
    }

    @Test
    fun detectsMissingNativeSpecialPlayerDriftAndRespectsValidSwornWithoutLevel() {
        val tick = DayTickEvent(
            date = date,
            heroes = listOf(
                HeroSnapshot(player, "Lu Su", nativeSocial = NativeSocialSnapshot(specialRelations = emptyMap())),
                HeroSnapshot(
                    wuGuotai,
                    "Wu Guotai",
                    nativeSocial = NativeSocialSnapshot(
                        specialRelations = mapOf(zhouYu to SpecialRelationType.SPOUSE),
                        playerRelationship = NativePlayerRelationship(
                            type = RelationType.SWORN_BOND,
                            stage = NativeRelationStage(RelationStage.BEST_BROTHER),
                            level = NativeRelationLevel(RelationLevel.LIFEBOUND),
                            metrics = NativePlayerMetrics(1831, 300, 300, 100),
                            total = 2531,
                        ),
                        outgoingLevels = emptyMap(),
                    ),
                ),
                HeroSnapshot(
                    zhouYu,
                    "Zhou Yu",
                    nativeSocial = NativeSocialSnapshot(
                        specialRelations = mapOf(wuGuotai to SpecialRelationType.SPOUSE),
                        playerRelationship = NativePlayerRelationship(
                            type = RelationType.FRIEND,
                            stage = NativeRelationStage(RelationStage.FRIEND),
                            level = NativeRelationLevel(RelationLevel.FRIEND),
                            metrics = NativePlayerMetrics(350, 0, 0, 0),
                            total = 350,
                        ),
                        outgoingLevels = mapOf(wuYi to NativeRelationLevel(RelationLevel.BLOOD_FEUD)),
                    ),
                ),
                HeroSnapshot(
                    wuYi,
                    "Wu Yi",
                    nativeSocial = NativeSocialSnapshot(
                        specialRelations = mapOf(player to SpecialRelationType.LOVER),
                        outgoingLevels = emptyMap(),
                    ),
                ),
            ),
        )
        val existing = mapOf(
            HeroPair.of(player, wuGuotai) to Relationship(
                HeroPair.of(player, wuGuotai),
                RelationType.FRIEND,
                RelationMetrics(favor = 400),
            ),
            HeroPair.of(zhouYu, wuYi) to Relationship(
                HeroPair.of(zhouYu, wuYi),
                RelationType.FRIEND,
                RelationMetrics(favor = 300),
            ),
            HeroPair.of(wuGuotai, wuYi) to Relationship(
                HeroPair.of(wuGuotai, wuYi),
                RelationType.SWORN_BOND,
            ),
        )
        val lines = mutableListOf<String>()
        tick.reconcileNativeSocialShadow(player, existing, includesNpcPairs = true) { lines.add(it) }

        val summary = lines.last().split(' ')
        // (wuGuotai, zhouYu) SPOUSE deduplicated once + (player, wuYi) LOVER = 2.
        assertTrue("missingNativeSpecial=2" in summary, lines.joinToString("\n"))
        assertTrue("playerMissingInDb=1" in summary, lines.joinToString("\n"))
        assertTrue("playerTypeDiffs=1" in summary, lines.joinToString("\n"))
        assertTrue("playerLevelDiffs=1" in summary, lines.joinToString("\n"))
        assertTrue("playerMetricsDiffs=1" in summary, lines.joinToString("\n"))
        assertTrue("npcLevelDiffs=1" in summary, lines.joinToString("\n"))
        // wuGuotai and wuYi both have non-null empty outgoingLevels on a SWORN_BOND pair -> valid, not a diff.
        assertTrue("npcSwornNoLevelValid=2" in summary, lines.joinToString("\n"))
    }

    @Test
    fun playerOnlyScopeSkipsNpcPairsAndCapsDetailLines() {
        val npcIds = (1..25).map { HeroId("npc_$it") }
        val tick = DayTickEvent(
            date = date,
            heroes = listOf(HeroSnapshot(player, "Player", nativeSocial = NativeSocialSnapshot(specialRelations = emptyMap()))) +
                npcIds.map {
                    HeroSnapshot(
                        it,
                        "Hero",
                        nativeSocial = NativeSocialSnapshot(
                            specialRelations = emptyMap(),
                            playerRelationship = NativePlayerRelationship(
                                type = RelationType.FRIEND,
                                stage = NativeRelationStage(RelationStage.FRIEND),
                                level = NativeRelationLevel(RelationLevel.FRIEND),
                                metrics = NativePlayerMetrics(300, 0, 0, 0),
                                total = 300,
                            ),
                        ),
                    )
                },
        )
        val existing = mapOf(
            HeroPair.of(npcIds[0], npcIds[1]) to Relationship(HeroPair.of(npcIds[0], npcIds[1]), RelationType.SPOUSE),
        )
        val lines = mutableListOf<String>()
        tick.reconcileNativeSocialShadow(player, existing, includesNpcPairs = false, maxDetails = 5) { lines.add(it) }

        val summary = lines.last().split(' ')
        assertTrue("scope=player_only" in summary)
        assertTrue("staleSpouseAbsent=0" in summary)
        assertTrue("playerMissingInDb=25" in summary)
        assertTrue("detailsEmitted=5" in summary)
        assertTrue(lines.count { it.startsWith("native_social_shadow_diff ") } == 5)
    }

    @Test
    fun legacyTicksWithoutNativeSocialEmitNothing() {
        val tick = DayTickEvent(
            date = date,
            heroes = listOf(HeroSnapshot(player, "Player"), HeroSnapshot(wuGuotai, "Wu Guotai")),
        )
        val lines = mutableListOf<String>()
        tick.reconcileNativeSocialShadow(player, emptyMap(), includesNpcPairs = true) { lines.add(it) }
        assertTrue(lines.isEmpty())
    }
}
