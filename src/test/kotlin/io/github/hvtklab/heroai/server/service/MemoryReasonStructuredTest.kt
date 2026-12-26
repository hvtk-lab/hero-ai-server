package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.event.BattleEndedEvent
import io.github.hvtklab.heroai.contract.event.BattleSide
import io.github.hvtklab.heroai.contract.social.journal.ReasonCode
import io.github.hvtklab.heroai.contract.social.journal.SocialReasonDto
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.hero.HeroStats
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.memory.journalDetail
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.compatibility.PairCompatibility
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.SocialInteractionResolver
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.ProposalDecisionHandler
import io.github.hvtklab.heroai.server.domain.social.feature.rivalry.LoveRivalDecisionHandler
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.RivalContestMode
import io.github.hvtklab.heroai.server.domain.social.settings.ConflictLevel
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

class MemoryReasonStructuredTest {
    private val player = HeroId("hero_player")
    private val npcA = HeroId("hero_npc_a")
    private val npcB = HeroId("hero_npc_b")

    @Test
    fun emittersPopulatePrimaryReasonCodeAndStructuredDetails() {
        var seq = 0
        val nextCmd = { CommandId("cmd-${++seq}") }

        val battleResult = BattleBondProcessor(Random(1), nextCmd).process(
            BattleEndedEvent(
                GameDate(190, 3, 1),
                CityId("city_xiapi"),
                "Xiapi",
                battleName = "The Battle of Xiapi",
                sides = listOf(
                    BattleSide(
                        won = false,
                        participantIds = listOf(player, npcA),
                        initialTroops = 12000,
                        remainingTroops = 4000,
                    ),
                ),
            ),
            playerHeroId = player,
            heroNames = mapOf(player.value to "Player", npcA.value to "Ally"),
        )
        assertEquals(MemoryReasonCode.BATTLE_COMRADE, battleResult.primaryReasonCode)
        assertEquals(
            listOf(
                SocialReasonDto(
                    code = ReasonCode("DEFEATED"),
                    params = mapOf(
                        "value" to "Player, Ally",
                        "ids" to "${player.value},${npcA.value}",
                        "troops" to "12000->4000",
                    ),
                ),
            ),
            battleResult.reasonDetails,
        )

        val resolver = SocialInteractionResolver(
            random = object : Random() {
                override fun nextBits(bitCount: Int): Int = 0
                override fun nextInt(until: Int): Int = 0
            },
            nextCommandId = nextCmd,
            conflictLevel = ConflictLevel.NORMAL,
        )
        val snapA = HeroSnapshot(player, "Player", cityId = CityId("city_luoyang"))
        val snapB = HeroSnapshot(npcA, "Partner", cityId = CityId("city_luoyang"))
        val conflict = resolver.resolve(
            snapA,
            snapB,
            Relationship(HeroPair.of(player, npcA), metrics = RelationMetrics(favor = 100)),
            PairCompatibility(base = io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityEvaluation(12, emptyList()), dynamic = DynamicCompatibility()),
            gameDay = 10,
            playerHeroId = player,
        )
        assertEquals(MemoryReasonCode.SOCIAL_CONFLICT, conflict.primaryReasonCode)
        assertTrue(conflict.reasonDetails.contains(journalDetail("COMPAT", "12")))
        assertTrue(conflict.reasonDetails.contains(journalDetail("CITY", "city_luoyang")))

        val proposals = ProposalDecisionHandler(maxSwornSiblings = 3, nextCommandId = nextCmd)
        for (kind in ProposalKind.entries) {
            val ctx = PendingChoiceContext.Proposal(
                commandId = nextCmd(),
                kind = kind,
                npcId = npcA,
                npcName = "NPC A",
                cityId = CityId("city_xuchang"),
                cityName = "Xuchang",
                effectivePoints = 1150,
                totalCompat = 26,
            )
            val accepted = proposals.resolve(ctx, accepted = true, player, emptyMap(), gameDay = 20, monthIndex = 1).memories.single()
            val declined = proposals.resolve(ctx, accepted = false, player, emptyMap(), gameDay = 20, monthIndex = 1).memories.single()
            assertTrue(accepted.primaryReasonCode?.name?.endsWith("_ACCEPTED") == true)
            assertTrue(declined.primaryReasonCode?.name?.endsWith("_DECLINED") == true)
            assertTrue(accepted.reasonDetails.contains(journalDetail("COMPAT", "26")))
        }

        val rivals = LoveRivalDecisionHandler(Random(1), nextCmd)
        val rivalCtx = PendingChoiceContext.LoveRival(
            commandId = nextCmd(),
            suitorId = npcA,
            suitorName = "Suitor",
            crushId = npcB,
            crushName = "Crush",
            cityId = CityId("city_changan"),
            cityName = "Changan",
            isMarriage = false,
            pairPoints = 820,
            totalCompat = 22,
            contestMode = RivalContestMode.DUEL,
            contestModeLabel = "Duel",
            playerContestScore = 400,
            suitorContestScore = 300,
            playerBaseCompat = 25,
            playerCrushFavor = 900,
        )
        val letDecide = rivals.resolve(rivalCtx, choiceIndex = 0, player, emptyMap(), 30, 2).memories.single()
        assertEquals(MemoryReasonCode.RIVAL_LET_DECIDE, letDecide.primaryReasonCode)
        assertTrue(letDecide.reasonDetails.any { it.code.value == "SCORES" })

        val blessed = rivals.resolve(rivalCtx, choiceIndex = 2, player, emptyMap(), 30, 2).memories.single()
        assertEquals(MemoryReasonCode.RIVAL_BLESSED, blessed.primaryReasonCode)
        assertTrue(blessed.reasonDetails.contains(journalDetail("STAGE", "confession")))

        val rejected = rivals.resolve(rivalCtx, choiceIndex = 3, player, emptyMap(), 30, 2).memories.single()
        assertEquals(MemoryReasonCode.RIVAL_REJECTED, rejected.primaryReasonCode)
    }

    @Test
    fun allMemoryReasonCodesExistInEverySocialUiLocaleCatalog() {
        val catalogs = File("../game-bridge/src/Hvtk.Social.UI/Locales")
        assumeTrue(catalogs.isDirectory, "Requires the game-bridge sibling checkout with Social UI catalogs")
        val files = catalogs.listFiles { file -> file.extension == "json" }.orEmpty()
        assertTrue(files.isNotEmpty())
        for (file in files) {
            val translations = ContractJson.decodeFromString<Map<String, String>>(file.readText())
            for (code in MemoryReasonCode.entries) {
                assertTrue(translations.containsKey("reason.${code.name}"), "${file.name} missing reason.${code.name}")
            }
        }
    }
}
