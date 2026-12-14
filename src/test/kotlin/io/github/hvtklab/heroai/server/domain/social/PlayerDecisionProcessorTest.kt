package io.github.hvtklab.heroai.server.domain.social

import io.github.hvtklab.heroai.contract.bridge.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.bridge.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.RivalContestMode
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlayerDecisionProcessorTest {
    @Test
    fun acceptAndDeclineProposalsUpdateStageCooldownAndCommands() {
        var seq = 0
        val processor = PlayerDecisionProcessor(
            random = Random(1),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val player = HeroId("hero_player")
        val npc = HeroId("hero_zhaoyun")
        val pair = HeroPair.of(player, npc)
        val ctx = PendingChoiceContext.Proposal(
            commandId = CommandId("cmd_prop"),
            kind = ProposalKind.SWORN,
            npcId = npc,
            npcName = "Zhao Yun",
            effectivePoints = 1200,
            totalCompat = 22,
        )

        val accepted = processor.process(
            context = ctx,
            choiceIndex = 0,
            playerHeroId = player,
            relationships = mapOf(pair to Relationship(pair = pair, metrics = RelationMetrics(favor = 1200))),
            gameDay = 1000,
            monthIndex = 2000,
        )
        assertEquals(HeroRelationType.SWORN_SIBLING, accepted.updatedRelationships.single().type)
        assertEquals(1300, accepted.updatedRelationships.single().metrics.total)
        val adj = accepted.commands.filterIsInstance<AdjustRelationMetricsCommand>().single()
        assertEquals(100, adj.delta.favor)
        val setCmd = accepted.commands.filterIsInstance<SetRelationCommand>().single()
        assertEquals(HeroRelationType.SWORN_SIBLING, setCmd.relationType)

        val declined = processor.process(
            context = ctx,
            choiceIndex = 1,
            playerHeroId = player,
            relationships = mapOf(pair to Relationship(pair = pair, metrics = RelationMetrics(favor = 1200))),
            gameDay = 1000,
            monthIndex = 2000,
        )
        assertEquals(2006, declined.updatedRelationships.single().cooldownUntilMonthIndex)
        assertTrue(declined.commands.isEmpty())
    }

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
    fun emitsSetRelationOnStageTransitionRejectsInvalidChoiceAndEnforcesSwornCapWhileAllowingPolygamy() {
        var seq = 0
        val processor = PlayerDecisionProcessor(
            random = Random(1),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val player = HeroId("hero_player")
        val suitor = HeroId("hero_lubu")
        val crush = HeroId("hero_diaochan")

        // Blessing pushes player-crush from 550 (FRIEND) -> 640 (CLOSE_FRIEND) and must emit SetRelationCommand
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
            playerCrushFavor = 550,
        )
        val blessed = processor.process(
            context = rivalCtx,
            choiceIndex = 2,
            playerHeroId = player,
            relationships = mapOf(
                HeroPair.of(player, crush) to Relationship(
                    pair = HeroPair.of(player, crush),
                    type = HeroRelationType.FRIEND,
                    metrics = RelationMetrics(favor = 550),
                ),
            ),
            gameDay = 1000,
            monthIndex = 2000,
        )
        assertTrue(
            blessed.commands.filterIsInstance<SetRelationCommand>().any {
                it.pair == HeroPair.of(player, crush) && it.relationType == HeroRelationType.CLOSE_FRIEND
            },
        )

        // Out-of-bounds choiceIndex is ignored safely and marked unresolved
        val invalid = processor.process(
            context = rivalCtx,
            choiceIndex = 99,
            playerHeroId = player,
            relationships = emptyMap(),
            gameDay = 1000,
            monthIndex = 2000,
        )
        assertFalse(invalid.resolved)
        assertTrue(invalid.updatedRelationships.isEmpty())
        assertTrue(invalid.commands.isEmpty())

        // Player has unlimited sworn siblings, so accepting a 4th sworn sibling succeeds
        val swornCtx = PendingChoiceContext.Proposal(
            commandId = CommandId("cmd_sworn"),
            kind = ProposalKind.SWORN,
            npcId = HeroId("hero_npc4"),
            npcName = "NPC 4",
            effectivePoints = 1200,
            totalCompat = 20,
        )
        val playerWithThreeSworn = mapOf(
            HeroPair.of(player, HeroId("s1")) to Relationship(HeroPair.of(player, HeroId("s1")), HeroRelationType.SWORN_SIBLING),
            HeroPair.of(player, HeroId("s2")) to Relationship(HeroPair.of(player, HeroId("s2")), HeroRelationType.SWORN_SIBLING),
            HeroPair.of(player, HeroId("s3")) to Relationship(HeroPair.of(player, HeroId("s3")), HeroRelationType.SWORN_SIBLING),
        )
        val allowedFourthSwornForPlayer = processor.process(
            context = swornCtx,
            choiceIndex = 0,
            playerHeroId = player,
            relationships = playerWithThreeSworn,
            gameDay = 1000,
            monthIndex = 2000,
        )
        assertEquals(HeroRelationType.SWORN_SIBLING, allowedFourthSwornForPlayer.updatedRelationships.single().type)

        // NPC sworn cap re-validation still prevents NPC from exceeding 3 sworn siblings
        val npcWithThreeSworn = mapOf(
            HeroPair.of(HeroId("hero_npc4"), HeroId("s1")) to Relationship(HeroPair.of(HeroId("hero_npc4"), HeroId("s1")), HeroRelationType.SWORN_SIBLING),
            HeroPair.of(HeroId("hero_npc4"), HeroId("s2")) to Relationship(HeroPair.of(HeroId("hero_npc4"), HeroId("s2")), HeroRelationType.SWORN_SIBLING),
            HeroPair.of(HeroId("hero_npc4"), HeroId("s3")) to Relationship(HeroPair.of(HeroId("hero_npc4"), HeroId("s3")), HeroRelationType.SWORN_SIBLING),
        )
        val blockedNpcSworn = processor.process(
            context = swornCtx,
            choiceIndex = 0,
            playerHeroId = player,
            relationships = npcWithThreeSworn,
            gameDay = 1000,
            monthIndex = 2000,
        )
        assertTrue(blockedNpcSworn.updatedRelationships.isEmpty())

        // Player polygamy is allowed: accepting a second marriage proposal succeeds
        val marryCtx = PendingChoiceContext.Proposal(
            commandId = CommandId("cmd_marry"),
            kind = ProposalKind.MARRY,
            npcId = HeroId("hero_wife2"),
            npcName = "Wife 2",
            effectivePoints = 1200,
            totalCompat = 24,
        )
        val acceptedSecondSpouse = processor.process(
            context = marryCtx,
            choiceIndex = 0,
            playerHeroId = player,
            relationships = mapOf(
                HeroPair.of(player, HeroId("hero_wife1")) to Relationship(
                    pair = HeroPair.of(player, HeroId("hero_wife1")),
                    type = HeroRelationType.SPOUSE,
                ),
            ),
            gameDay = 1000,
            monthIndex = 2000,
        )
        assertEquals(HeroRelationType.SPOUSE, acceptedSecondSpouse.updatedRelationships.single().type)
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
