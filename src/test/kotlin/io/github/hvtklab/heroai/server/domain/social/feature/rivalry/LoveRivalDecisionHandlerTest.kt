package io.github.hvtklab.heroai.server.domain.social.feature.rivalry

import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.PlayerDecisionProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.RivalContestMode
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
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
                    metrics = RelationMetrics(favor = 850),
                ),
            ),
            gameDay = 1000,
            monthIndex = 2000,
        )
        assertEquals(2, blessed.commands.filterIsInstance<AdjustRelationMetricsCommand>().size)
        val suitorCrushBlessed = blessed.updatedRelationships.first { it.pair == HeroPair.of(suitor, crush) }
        assertEquals(SpecialRelationType.BELOVED, suitorCrushBlessed.specialRole)

        val contestWon = processor.process(
            context = rivalCtx,
            choiceIndex = 1,
            playerHeroId = player,
            relationships = mapOf(
                HeroPair.of(suitor, crush) to Relationship(
                    pair = HeroPair.of(suitor, crush),
                    specialRole = SpecialRelationType.LOVER,
                    metrics = RelationMetrics(favor = 850),
                ),
            ),
            gameDay = 1000,
            monthIndex = 2000,
        )
        val suitorCrushLost = contestWon.updatedRelationships.first { it.pair == HeroPair.of(suitor, crush) }
        assertEquals(null, suitorCrushLost.specialRole)
        assertEquals(RelationStage.GOOD_FRIEND, suitorCrushLost.aToB.stage)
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
                    specialRole = SpecialRelationType.LOVER,
                    metrics = RelationMetrics(favor = 500),
                ),
            ),
            gameDay = 1000,
            monthIndex = 2000,
        )
        val downgraded = contestWon.updatedRelationships.first { it.pair == HeroPair.of(suitor, crush) }
        assertEquals(350, downgraded.metrics.total)
        assertEquals(null, downgraded.specialRole)
        assertEquals(RelationStage.FRIEND, downgraded.aToB.stage)
        assertTrue(
            contestWon.updatedRelationships.any {
                it.pair == HeroPair.of(suitor, crush) && it.aToB.stage == RelationStage.FRIEND
            },
        )
        assertTrue(
            contestWon.commands.filterIsInstance<SetRelationCommand>().none {
                it.pair == HeroPair.of(suitor, crush)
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
                    specialRole = SpecialRelationType.SWORN_BOND,
                ),
            ),
            gameDay = 1000,
            monthIndex = 2000,
        )
        assertTrue(blockedByCustomNpcCap.updatedRelationships.isEmpty())
    }

    @Test
    fun loveRivalRejectChoiceBlocksSuitorSetsCooldownAndRecordsMemoryAndNotification() {
        var seq = 0
        val processor = PlayerDecisionProcessor(
            random = Random(1),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val player = HeroId("hero_player")
        val suitor = HeroId("hero_lubu")
        val crush = HeroId("hero_diaochan")
        val pair = HeroPair.of(suitor, crush)

        for (isMarriage in listOf(false, true)) {
            val initialRole = if (isMarriage) SpecialRelationType.LOVER else null
            val rivalCtx = PendingChoiceContext.LoveRival(
                commandId = CommandId("cmd_reject_$isMarriage"),
                suitorId = suitor,
                suitorName = "Lu Bu",
                crushId = crush,
                crushName = "Diao Chan",
                isMarriage = isMarriage,
                pairPoints = 1050,
                totalCompat = 20,
                contestMode = RivalContestMode.DUEL,
                contestModeLabel = "Duel",
                playerContestScore = 500,
                suitorContestScore = 900,
                playerBaseCompat = 10,
                playerCrushFavor = 0,
            )

            val rejected = processor.process(
                context = rivalCtx,
                choiceIndex = 3,
                playerHeroId = player,
                relationships = mapOf(
                    pair to Relationship(
                        pair = pair,
                        specialRole = initialRole,
                        metrics = RelationMetrics(favor = 1050),
                    ),
                ),
                gameDay = 1000,
                monthIndex = 2000,
            )

            assertTrue(rejected.resolved)
            assertTrue(rejected.commands.filterIsInstance<SetRelationCommand>().isEmpty())
            val updated = rejected.updatedRelationships.single()
            assertEquals(initialRole, updated.specialRole)
            assertEquals(2000 + BondRules.REJECTION_COOLDOWN_MONTHS, updated.cooldownUntilMonthIndex)
            assertEquals(1000, updated.lastInteractionDay)

            val notice = rejected.commands.filterIsInstance<ShowNotificationCommand>().single()
            assertEquals("social.rival.rejected.title", notice.title.templateKey)
            assertEquals("social.rival.rejected.body", notice.message.templateKey)

            val memory = rejected.memories.single()
            assertEquals("journal.rival_rejected", memory.content.templateKey)
            assertEquals(listOf(player, suitor, crush), memory.participantIds)
        }
    }

    @Test
    fun allLoveRivalBranchesWithdrawWithoutPointsSuccessOrBondWhenSuitorAndCrushAreRelated() {
        val processor = PlayerDecisionProcessor(random = Random(1), nextCommandId = { CommandId("cmd-rw") })
        val player = HeroId("hero_player")
        val suitor = HeroId("hero_suitor")
        val crush = HeroId("hero_crush")
        val pair = HeroPair.of(suitor, crush)
        fun edge(o: String, t: String) = FamilyEvidenceEdgeEntity(
            campaignKey = "c", ownerId = o, targetId = t,
            source = FamilyEvidenceSource.SCENARIO, slot = FamilyEvidenceSlot.FATHERS,
            role = FamilyEdgeRole.FATHER, observedDay = 1,
        )
        val cousinEvidence = PreparedFamilyEvidence.prepare(
            "c", 10,
            listOf(edge("hero_suitor", "p1"), edge("hero_crush", "p2"), edge("p1", "gp"), edge("p2", "gp")),
        )
        val rivalCtx = PendingChoiceContext.LoveRival(
            commandId = CommandId("cmd_rival_kin"),
            suitorId = suitor,
            suitorName = "Suitor",
            crushId = crush,
            crushName = "Crush",
            isMarriage = true,
            pairPoints = 1100,
            totalCompat = 24,
            contestMode = RivalContestMode.DUEL,
            contestModeLabel = "Duel",
            playerContestScore = 800,
            suitorContestScore = 700,
            playerBaseCompat = 20,
            playerCrushFavor = 700,
        )
        for (choiceIndex in 0..3) {
            val res = processor.process(
                context = rivalCtx,
                choiceIndex = choiceIndex,
                playerHeroId = player,
                relationships = mapOf(pair to Relationship(pair, metrics = RelationMetrics(favor = 1100))),
                gameDay = 10,
                monthIndex = 100,
                familyEvidence = cousinEvidence,
            )
            assertTrue(res.withdrawn, "Expected rival branch $choiceIndex to withdraw")
            assertTrue(res.commands.isEmpty())
            assertTrue(res.updatedRelationships.isEmpty())
            assertTrue(res.memories.isEmpty())
        }
    }
}
