package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.server.domain.social.model.RelationType
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.PlayerDecisionProcessor
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProposalDecisionHandlerTest {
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
        assertEquals(RelationType.SWORN_BOND, accepted.updatedRelationships.single().type)
        assertEquals(1200, accepted.updatedRelationships.single().metrics.total)
        assertTrue(accepted.commands.filterIsInstance<AdjustRelationMetricsCommand>().isEmpty())
        val setCmd = accepted.commands.filterIsInstance<SetRelationCommand>().single()
        assertEquals(BondType.SWORN_BOND, setCmd.relation)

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
    fun swornProposalRejectedWhenAlreadyLoverOrSpouseAndViceVersa() {
        var seq = 0
        val processor = PlayerDecisionProcessor(
            random = Random(1),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val player = HeroId("hero_player")
        val npc = HeroId("hero_diaochan")
        val pair = HeroPair.of(player, npc)

        fun accept(kind: ProposalKind, existingType: RelationType) = processor.process(
            context = PendingChoiceContext.Proposal(
                commandId = CommandId("cmd_prop"),
                kind = kind,
                npcId = npc,
                npcName = "Diaochan",
                effectivePoints = 1200,
                totalCompat = 28,
            ),
            choiceIndex = 0,
            playerHeroId = player,
            relationships = mapOf(
                pair to Relationship(pair = pair, type = existingType, metrics = RelationMetrics(favor = 1200)),
            ),
            gameDay = 1000,
            monthIndex = 2000,
        )

        for (type in listOf(RelationType.BELOVED, RelationType.LOVER, RelationType.SPOUSE)) {
            val result = accept(ProposalKind.SWORN, type)
            assertTrue(result.commands.isEmpty(), "SWORN must not overwrite $type")
            assertTrue(result.updatedRelationships.isEmpty(), "SWORN must not update $type")
        }

        for (kind in listOf(ProposalKind.CONFESS, ProposalKind.MARRY)) {
            val result = accept(kind, RelationType.SWORN_BOND)
            assertTrue(result.commands.isEmpty(), "$kind must not overwrite SWORN_BOND")
            assertTrue(result.updatedRelationships.isEmpty(), "$kind must not update SWORN_BOND")
        }
    }

    @Test
    fun confessAndMarryAcceptOmitDoubleBonusAndAllowWidowedNpcWithDeadSpouseRow() {
        var seq = 0
        val processor = PlayerDecisionProcessor(
            random = Random(1),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val player = HeroId("WJ10028")
        val wuGuotai = HeroId("WJ10039")
        val sunJianDead = HeroId("WJ10038")
        val playerPair = HeroPair.of(player, wuGuotai)
        val deadSpousePair = HeroPair.of(sunJianDead, wuGuotai)
        val liveRoster = setOf(player, wuGuotai)

        val confessResult = processor.process(
            context = PendingChoiceContext.Proposal(
                commandId = CommandId("cmd_confess"),
                kind = ProposalKind.CONFESS,
                npcId = wuGuotai,
                npcName = "Wu Guotai",
                effectivePoints = 900,
                totalCompat = 24,
            ),
            choiceIndex = 0,
            playerHeroId = player,
            relationships = mapOf(
                deadSpousePair to Relationship(deadSpousePair, RelationType.SPOUSE, RelationMetrics(favor = 1100)),
                playerPair to Relationship(playerPair, RelationType.FRIEND, RelationMetrics(favor = 900)),
            ),
            gameDay = 72710,
            monthIndex = 2345,
            liveHeroIds = liveRoster,
        )
        assertEquals(RelationType.BELOVED, confessResult.updatedRelationships.single().type)
        assertEquals(900, confessResult.updatedRelationships.single().metrics.total)
        assertTrue(confessResult.commands.filterIsInstance<AdjustRelationMetricsCommand>().isEmpty())
        assertEquals(BondType.BELOVED, confessResult.commands.filterIsInstance<SetRelationCommand>().single().relation)

        val marryResult = processor.process(
            context = PendingChoiceContext.Proposal(
                commandId = CommandId("cmd_marry"),
                kind = ProposalKind.MARRY,
                npcId = wuGuotai,
                npcName = "Wu Guotai",
                effectivePoints = 1200,
                totalCompat = 28,
            ),
            choiceIndex = 0,
            playerHeroId = player,
            relationships = mapOf(
                deadSpousePair to Relationship(deadSpousePair, RelationType.SPOUSE, RelationMetrics(favor = 1100)),
                playerPair to Relationship(playerPair, RelationType.BELOVED, RelationMetrics(favor = 1200)),
            ),
            gameDay = 72740,
            monthIndex = 2346,
            liveHeroIds = liveRoster,
        )
        assertEquals(RelationType.SPOUSE, marryResult.updatedRelationships.single().type)
        assertEquals(1200, marryResult.updatedRelationships.single().metrics.total)
        assertTrue(marryResult.commands.filterIsInstance<AdjustRelationMetricsCommand>().isEmpty())
        assertEquals(BondType.SPOUSE, marryResult.commands.filterIsInstance<SetRelationCommand>().single().relation)
    }
}
