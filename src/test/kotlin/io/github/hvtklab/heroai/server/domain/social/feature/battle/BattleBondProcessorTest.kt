package io.github.hvtklab.heroai.server.domain.social.feature.battle

import io.github.hvtklab.heroai.contract.bridge.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.bridge.command.NotificationImportance
import io.github.hvtklab.heroai.contract.bridge.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.bridge.event.BattleEndedEvent
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.i18n.CityParam
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BattleBondProcessorTest {
    @Test
    fun returnsEmptyResultWhenFewerThanTwoUniqueParticipants() {
        val processor = BattleBondProcessor(random = Random(42))
        val solo = HeroId("hero_caocao")
        val result = processor.process(
            event = BattleEndedEvent(
                date = GameDate(190, 5, 12),
                cityId = CityId("city_xuchang"),
                cityName = "Xuchang",
                won = true,
                participantIds = listOf(solo, solo),
            ),
            playerHeroId = solo,
        )

        assertTrue(result.commands.isEmpty())
        assertTrue(result.pairDeltas.isEmpty())
        assertEquals(0, result.dynamicCompatDelta)
        assertNull(result.memoryContent)
        assertTrue(result.participantIds.isEmpty())
    }

    @Test
    fun generatesAllUnorderedPairsWonDynamicCompatAndPlayerNotification() {
        var seq = 0
        val processor = BattleBondProcessor(
            random = Random(1234),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val playerId = HeroId("hero_caocao")
        val xiahou = HeroId("hero_xiahou")
        val xunYu = HeroId("hero_xunyu")

        val result = processor.process(
            event = BattleEndedEvent(
                date = GameDate(190, 5, 12),
                cityId = CityId("city_guandu"),
                cityName = "Guandu",
                won = true,
                participantIds = listOf(playerId, xiahou, xiahou, xunYu),
            ),
            playerHeroId = playerId,
        )

        // 2 player pairs emit AdjustRelationMetricsCommand + 1 notification = 3 commands; all C(3,2)=3 pairs recorded in pairDeltas
        assertEquals(3, result.commands.size)
        assertEquals(BattleBondProcessor.WON_DYNAMIC_COMPAT, result.dynamicCompatDelta)
        val adjustments = result.commands.filterIsInstance<AdjustRelationMetricsCommand>()
        assertEquals(2, adjustments.size)
        assertTrue(adjustments.all { it.pair.heroA == playerId || it.pair.heroB == playerId })
        assertEquals(3, result.pairDeltas.size)

        val note = result.commands.last() as ShowNotificationCommand
        assertEquals("battle.bond.won.title", note.title.templateKey)
        assertEquals("battle.bond.won.body", note.message.templateKey)
        assertEquals(CityParam(CityId("city_guandu"), "Guandu"), note.message.params["city"])
        assertEquals(NotificationImportance.DEFAULT, note.importance)
        assertEquals(xiahou, note.subjectHeroId)

        assertEquals(listOf(playerId, xiahou, xunYu), result.participantIds)
        for (adj in adjustments) {
            assertTrue(adj.delta.favor in 4..8)
            assertTrue(adj.delta.respect in 2..5)
            assertTrue(adj.delta.gratitude in 1..4)
            assertTrue(adj.delta.approval in 1..3)
            assertEquals(adj.delta, result.pairDeltas[adj.pair])
        }
    }

    @Test
    fun generatesNpcOnlyLostBattlePairsWithoutNotification() {
        val processor = BattleBondProcessor(random = Random(7))
        val zhangFei = HeroId("hero_zhangfei")
        val guanYu = HeroId("hero_guanyu")
        val playerId = HeroId("hero_liubei")

        val result = processor.process(
            event = BattleEndedEvent(
                date = GameDate(190, 8, 4),
                cityId = CityId("city_xiapi"),
                cityName = "Xiapi",
                won = false,
                participantIds = listOf(zhangFei, guanYu),
            ),
            playerHeroId = playerId,
        )

        assertTrue(result.commands.isEmpty())
        assertEquals(BattleBondProcessor.LOST_DYNAMIC_COMPAT, result.dynamicCompatDelta)
        val npcPair = HeroPair.of(guanYu, zhangFei)
        val delta = result.pairDeltas.getValue(npcPair)
        assertTrue(delta.favor in 1..3)
        assertEquals(0, delta.respect)
        assertTrue(delta.gratitude in 1..2)
        assertEquals(0, delta.approval)
    }
}
