package io.github.hvtklab.heroai.server.domain.social.feature.rivalry

import io.github.hvtklab.heroai.contract.bridge.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.bridge.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.PlayerDecisionProcessor
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.RivalContestMode
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LoveRivalDecisionHandlerTest {
    @Test
    fun loveRivalBlessingAndContestWinProduceExpectedOutcomes() {
        var seq = 0
        val processor = PlayerDecisionProcessor(
            random = Random(1),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val player = HeroId("hero_player")
        val suitor = HeroId("hero_lubu")
        val crush = HeroId("hero_diaochan")
        val rivalCtx = PendingChoiceContext.LoveRival(
            commandId = CommandId("cmd_rival"),
            suitorId = suitor,
            suitorName = "Lu Bu",
            crushId = crush,
            crushName = "Diao Chan",
            isMarriage = false,
            pairPoints = 850,
            totalCompat = 18,
            contestMode = RivalContestMode.DUEL,
            contestModeLabel = "Duel",
            playerContestScore = 800,
            suitorContestScore = 600,
            playerBaseCompat = 20,
            playerCrushFavor = 750,
        )

        val blessed = processor.process(
            context = rivalCtx,
            choiceIndex = 2,
            playerHeroId = player,
            relationships = mapOf(
                HeroPair.of(suitor, crush) to Relationship(
                    pair = HeroPair.of(suitor, crush),
                    type = HeroRelationType.CLOSE_FRIEND,
                    metrics = RelationMetrics(favor = 850),
                ),
            ),
            gameDay = 1000,
            monthIndex = 2000,
        )
        assertEquals(2, blessed.commands.filterIsInstance<AdjustRelationMetricsCommand>().size)
        val suitorCrushBlessed = blessed.updatedRelationships.first { it.pair == HeroPair.of(suitor, crush) }
        assertEquals(HeroRelationType.LOVER, suitorCrushBlessed.type)

        val contestWon = processor.process(
            context = rivalCtx,
            choiceIndex = 1,
            playerHeroId = player,
            relationships = mapOf(
                HeroPair.of(suitor, crush) to Relationship(
                    pair = HeroPair.of(suitor, crush),
                    type = HeroRelationType.LOVER,
                    metrics = RelationMetrics(favor = 850),
                ),
            ),
            gameDay = 1000,
            monthIndex = 2000,
        )
        val suitorCrushLost = contestWon.updatedRelationships.first { it.pair == HeroPair.of(suitor, crush) }
        assertEquals(HeroRelationType.CLOSE_FRIEND, suitorCrushLost.type)
        assertEquals(700, suitorCrushLost.metrics.favor)
        assertEquals(2012, suitorCrushLost.cooldownUntilMonthIndex)
    }

    @Test
    fun loveRivalContestWinSyncsDowngradedStageAndRespectsConfiguredSwornCap() {
        var seq = 0
        val processor = PlayerDecisionProcessor(
            random = Random(1),
            maxSwornSiblings = 1,
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val player = HeroId("hero_player")
        val suitor = HeroId("hero_lubu")
        val crush = HeroId("hero_diaochan")
        val rivalCtx = PendingChoiceContext.LoveRival(
            commandId = CommandId("cmd_rival_stage"),
            suitorId = suitor,
            suitorName = "Lu Bu",
            crushId = crush,
            crushName = "Diao Chan",
            isMarriage = false,
            pairPoints = 500,
            totalCompat = 18,
            contestMode = RivalContestMode.DUEL,
            contestModeLabel = "Duel",
            playerContestScore = 900,
            suitorContestScore = 500,
            playerBaseCompat = 20,
            playerCrushFavor = 800,
        )

        val contestWon = processor.process(
            context = rivalCtx,
            choiceIndex = 1,
            playerHeroId = player,
            relationships = mapOf(
                HeroPair.of(suitor, crush) to Relationship(
                    pair = HeroPair.of(suitor, crush),
                    type = HeroRelationType.LOVER,
                    metrics = RelationMetrics(favor = 500),
                ),
            ),
            gameDay = 1000,
            monthIndex = 2000,
        )
        val downgraded = contestWon.updatedRelationships.first { it.pair == HeroPair.of(suitor, crush) }
        assertEquals(350, downgraded.metrics.total)
        assertEquals(HeroRelationType.FRIEND, downgraded.type)
        assertTrue(
            contestWon.commands.filterIsInstance<SetRelationCommand>().any {
                it.pair == HeroPair.of(suitor, crush) && it.relationType == HeroRelationType.FRIEND
            },
        )

        val swornCtx = PendingChoiceContext.Proposal(
            commandId = CommandId("cmd_sworn_cap"),
            kind = ProposalKind.SWORN,
            npcId = HeroId("hero_npc2"),
            npcName = "NPC 2",
            effectivePoints = 1200,
            totalCompat = 20,
        )
        val blockedByCustomNpcCap = processor.process(
            context = swornCtx,
            choiceIndex = 0,
            playerHeroId = player,
            relationships = mapOf(
                HeroPair.of(HeroId("hero_npc2"), HeroId("s1")) to Relationship(
                    pair = HeroPair.of(HeroId("hero_npc2"), HeroId("s1")),
                    type = HeroRelationType.SWORN_SIBLING,
                ),
            ),
            gameDay = 1000,
            monthIndex = 2000,
        )
        assertTrue(blockedByCustomNpcCap.updatedRelationships.isEmpty())
    }
}
