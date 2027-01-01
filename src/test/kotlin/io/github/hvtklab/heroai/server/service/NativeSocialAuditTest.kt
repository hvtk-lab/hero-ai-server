package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerMetrics
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerRelationship
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationLevel
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class NativeSocialAuditTest {
    private val player = HeroId("player")
    private val npc = HeroId("npc")
    private val outside = HeroId("outside")
    private val tick = DayTickEvent(
        GameDate(190, 3, 15),
        listOf(HeroSnapshot(player, "Private player"), HeroSnapshot(npc, "Private hero")),
    )

    @Test
    fun swornProgressionDoesNotRequireOutgoingLevelsAndPreservesObservations() {
        for ((stage, code) in listOf(RelationStage.GOOD_BROTHER to 6, RelationStage.BEST_BROTHER to 7)) {
            val pair = NativePlayerRelationship(
                NativeRelationStage(stage), NativeRelationLevel(unknownCode = code),
                NativePlayerMetrics(1831, 300, 300, 100), 2531,
            )
            val observed = NativeSocialSnapshot(playerRelationship = pair, outgoingLevels = emptyMap())
            val input = tick.copy(heroes = listOf(tick.heroes.first(), tick.heroes.last().copy(nativeSocial = observed)))
            val lines = mutableListOf<String>()
            assertSame(input, input.reportNativeSocialObservations(player) { lines.add(it) })
            val fields = lines.single().split(' ')
            assertTrue("playerSwornStages=[${stage.name}:1]" in fields)
            assertTrue("unknownPlayerLevelCodes=[$code:1]" in fields)
            assertTrue("unknownOutgoingLevelCodes=[]" in fields)
        }
    }

    @Test
    fun countsOnlyExplicitNegativeLevelsWithoutInferringReverseOrUnknownValues() {
        val levels = RelationLevel.entries.filter { it.tier < 0 }
        val outgoing = levels.associate { HeroId("target_${it.name}") to NativeRelationLevel(it) } +
            (outside to NativeRelationLevel(unknownCode = -6)) +
            (player to NativeRelationLevel(RelationLevel.FRIEND))
        val npcRow = tick.heroes.last().copy(nativeSocial = NativeSocialSnapshot(outgoingLevels = outgoing))
        val input = tick.copy(heroes = listOf(tick.heroes.first(), npcRow))
        val lines = mutableListOf<String>()
        assertSame(input, input.reportNativeSocialObservations(player) { lines.add(it) })
        val fields = lines.single().split(' ')
        val expected = levels.map { it.name }.sorted().joinToString(",") { "$it:1" }
        assertTrue("negativeOutgoingLevels=[$expected]" in fields)
        assertTrue("unknownOutgoingLevelCodes=[-6:1]" in fields)
        assertTrue("oneWayLevels=0" in fields)
    }

    @Test
    fun legacyTicksPassThroughWithoutAudit() {
        assertSame(tick, tick.reportNativeSocialObservations(player) { error(it) })
    }

    @Test
    fun auditPreservesNativeSocialAndCountsOnlyVerifiableDirections() {
        val unknown = NativeRelationLevel(unknownCode = 0)
        val observed = NativeSocialSnapshot(
            playerRelationship = NativePlayerRelationship(
                NativeRelationStage(unknownCode = 31), unknown,
                NativePlayerMetrics(1, 2, 3, 4), -350,
            ),
            outgoingLevels = mapOf(player to unknown, outside to NativeRelationLevel(unknownCode = -5)),
        )
        val input = tick.copy(
            heroes = listOf(
                tick.heroes.first().copy(nativeSocial = NativeSocialSnapshot(
                    outgoingLevels = emptyMap(),
                    bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = emptySet()),
                )),
                tick.heroes.last().copy(nativeSocial = observed),
            ),
            referencedHeroNames = mapOf(outside to "Private name"),
        )
        val lines = mutableListOf<String>()
        assertSame(input, input.reportNativeSocialObservations(player) { lines.add(it) })
        val line = lines.single()
        assertFalse("Private" in line)
        for (field in listOf(
            "playerObservations=1", "totalVsSumDifferences=1",
            "levelMaps=2", "emptyLevelMaps=1", "oneWayLevels=1", "unknownLevels=3",
            "unknownPlayerLevelCodes=[0:1]", "unknownOutgoingLevelCodes=[-5:1,0:1]",
            "unknownStageCodes=[31:1]", "unknownStages=1", "bondSnapshots=1", "emptyBondSnapshots=1", "referencedNames=1",
        )) assertTrue(field in line.split(' '), line)
    }
}
