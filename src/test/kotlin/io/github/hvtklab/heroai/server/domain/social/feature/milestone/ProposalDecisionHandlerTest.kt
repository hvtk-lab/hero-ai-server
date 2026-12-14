package io.github.hvtklab.heroai.server.domain.social.feature.milestone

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
}
