package io.github.hvtklab.heroai.server.domain.social.feature.battle

import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.NotificationImportance
import io.github.hvtklab.heroai.contract.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.event.BattleEndedEvent
import io.github.hvtklab.heroai.contract.event.BattleSide
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.common.i18n.CityParam
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.FactionId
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
                sides = listOf(BattleSide(won = true, participantIds = listOf(solo, solo))),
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
                sides = listOf(BattleSide(won = true, participantIds = listOf(playerId, xiahou, xiahou, xunYu))),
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
                sides = listOf(BattleSide(won = false, participantIds = listOf(zhangFei, guanYu))),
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

    @Test
    fun structuredTwoSidedBattleBuildsUnifiedMemoryAndPerSideComradeDeltas() {
        val processor = BattleBondProcessor(random = Random(99))
        val gongsun = HeroId("WJ10377")
        val zhaoYun = HeroId("WJ10171")
        val caoCao = HeroId("WJ10060")
        val xiahou = HeroId("WJ10008")
        val names = mapOf(
            gongsun.value to "Gongsun Zan",
            zhaoYun.value to "Zhao Yun",
            caoCao.value to "Cao Cao",
            xiahou.value to "Xiahou Dun",
        )

        val result = processor.process(
            event = BattleEndedEvent(
                date = GameDate(201, 7, 23),
                cityId = CityId("CS1076"),
                cityName = "Yunzhong",
                battleName = "The Battle of Yunzhong",
                sides = listOf(
                    BattleSide(
                        factionId = FactionId(gongsun.value),
                        won = true,
                        participantIds = listOf(gongsun, zhaoYun),
                        initialTroops = 29104,
                        remainingTroops = 22053,
                    ),
                    BattleSide(
                        factionId = FactionId(caoCao.value),
                        won = false,
                        participantIds = listOf(caoCao, xiahou),
                        initialTroops = 32312,
                        remainingTroops = 1,
                    ),
                ),
            ),
            heroNames = names,
        )

        assertEquals("journal.battle_summary", result.memoryContent?.templateKey)
        assertEquals(
            "The Battle of Yunzhong: Gongsun Zan defeated Cao Cao.",
            result.memoryContent?.fallbackText,
        )
        assertEquals(listOf(gongsun, zhaoYun, caoCao, xiahou), result.participantIds)
        assertEquals(2, result.pairDeltas.size)
        assertEquals(BattleBondProcessor.WON_DYNAMIC_COMPAT, result.pairCompatDeltas[HeroPair.of(gongsun, zhaoYun)])
        assertEquals(BattleBondProcessor.LOST_DYNAMIC_COMPAT, result.pairCompatDeltas[HeroPair.of(caoCao, xiahou)])

        val victors = result.reasonDetails.first { it.code.value == "VICTORS" }
        assertEquals("Gongsun Zan, Zhao Yun", victors.params["value"])
        assertEquals("WJ10377,WJ10171", victors.params["ids"])
        assertEquals("29104->22053", victors.params["troops"])

        val defeated = result.reasonDetails.first { it.code.value == "DEFEATED" }
        assertEquals("Cao Cao, Xiahou Dun", defeated.params["value"])
        assertEquals("WJ10060,WJ10008", defeated.params["ids"])
        assertEquals("32312->1", defeated.params["troops"])
    }

    @Test
    fun structuredSoloBanditSkirmishIsSkippedWhileFactionDuelAndComradeBanditBattleAreRecorded() {
        val processor = BattleBondProcessor(random = Random(11))
        val heroA = HeroId("WJ10025")
        val heroB = HeroId("WJ10026")

        val soloBandit = processor.process(
            event = BattleEndedEvent(
                date = GameDate(201, 8, 1),
                cityId = CityId("CS1057"),
                cityName = "Jian'an",
                battleName = "The Battle of Jian'an",
                sides = listOf(
                    BattleSide(factionId = FactionId("WJ10020"), won = true, participantIds = listOf(heroA), initialTroops = 57105, remainingTroops = 56117),
                    BattleSide(factionId = null, won = false, participantIds = emptyList(), initialTroops = 20000, remainingTroops = 1),
                ),
            ),
        )
        assertNull(soloBandit.memoryContent)
        assertTrue(soloBandit.participantIds.isEmpty())

        val twoVsBandit = processor.process(
            event = BattleEndedEvent(
                date = GameDate(201, 8, 2),
                cityId = CityId("CS1057"),
                cityName = "Jian'an",
                battleName = "The Battle of Jian'an",
                sides = listOf(
                    BattleSide(factionId = FactionId("WJ10020"), won = true, participantIds = listOf(heroA, heroB), initialTroops = 50000, remainingTroops = 48000),
                    BattleSide(factionId = null, won = false, participantIds = emptyList(), initialTroops = 20000, remainingTroops = 1),
                ),
            ),
            heroNames = mapOf("WJ10020" to "Sun Ce", heroA.value to "Taishi Ci", heroB.value to "Zhou Yu"),
        )
        assertEquals("journal.battle_summary.vs_bandits", twoVsBandit.memoryContent?.templateKey)
        assertEquals(1, twoVsBandit.pairDeltas.size)
        assertEquals(listOf(heroA, heroB), twoVsBandit.participantIds)
    }
}
