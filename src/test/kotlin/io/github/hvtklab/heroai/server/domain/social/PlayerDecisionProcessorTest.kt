package io.github.hvtklab.heroai.server.domain.social

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.PlayerDecisionResult
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.RivalContestMode
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlayerDecisionProcessorTest {
    @Test
    fun savedPendingChoicesKeepTheirDiscriminatorAndFields() {
        val payloads = listOf(
            """{"type":"proposal","commandId":"cmd1","kind":"SWORN","npcId":"npc","npcName":"A",
                "cityId":"city","cityName":"City","effectivePoints":1200,"totalCompat":22}""",
            """{"type":"love_rival","commandId":"cmd2","suitorId":"a","suitorName":"A","crushId":"b",
                "crushName":"B","cityId":"city","cityName":"City","isMarriage":false,"pairPoints":850,
                "totalCompat":18,"contestMode":"DUEL","contestModeLabel":"Duel","playerContestScore":800,
                "suitorContestScore":600,"playerBaseCompat":20,"playerCrushFavor":550}""",
        )
        for (payload in payloads) {
            val choice = ContractJson.decodeFromString<PendingChoiceContext>(payload)
            val encoded = ContractJson.encodeToString<PendingChoiceContext>(choice)
            assertEquals(ContractJson.parseToJsonElement(payload), ContractJson.parseToJsonElement(encoded))
            val invalid = PlayerDecisionProcessor().process(choice, -1, HeroId("player"), emptyMap(), 1, 1)
            assertEquals(PlayerDecisionResult(resolved = false), invalid)
        }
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

        // Blessing pushes player-crush from 250 (ACQUAINTED) -> 340 (FRIEND) and must emit SetRelationCommand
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
            playerCrushFavor = 250,
        )
        val blessed = processor.process(
            context = rivalCtx,
            choiceIndex = 2,
            playerHeroId = player,
            relationships = mapOf(
                HeroPair.of(player, crush) to Relationship(
                    pair = HeroPair.of(player, crush),
                    metrics = RelationMetrics(favor = 250),
                    stage = RelationStage.NONE,
                ),
            ),
            gameDay = 1000,
            monthIndex = 2000,
        )
        assertTrue(
            blessed.updatedRelationships.any {
                it.pair == HeroPair.of(player, crush) && it.aToB.stage == RelationStage.FRIEND
            },
        )
        assertTrue(
            blessed.commands.filterIsInstance<SetRelationCommand>().none {
                it.pair == HeroPair.of(player, crush)
            },
        )

        // Out-of-bounds choiceIndex is ignored safely and marked unresolved
        for (outOfBounds in listOf(-1, 4, 99)) {
            val invalid = processor.process(
                context = rivalCtx,
                choiceIndex = outOfBounds,
                playerHeroId = player,
                relationships = emptyMap(),
                gameDay = 1000,
                monthIndex = 2000,
            )
            assertFalse(invalid.resolved)
            assertTrue(invalid.updatedRelationships.isEmpty())
            assertTrue(invalid.commands.isEmpty())
        }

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
            HeroPair.of(player, HeroId("s1")) to Relationship(HeroPair.of(player, HeroId("s1")), bond = BondType.SWORN_BOND),
            HeroPair.of(player, HeroId("s2")) to Relationship(HeroPair.of(player, HeroId("s2")), bond = BondType.SWORN_BOND),
            HeroPair.of(player, HeroId("s3")) to Relationship(HeroPair.of(player, HeroId("s3")), bond = BondType.SWORN_BOND),
        )
        val allowedFourthSwornForPlayer = processor.process(
            context = swornCtx,
            choiceIndex = 0,
            playerHeroId = player,
            relationships = playerWithThreeSworn,
            gameDay = 1000,
            monthIndex = 2000,
        )
        assertEquals(BondType.SWORN_BOND, allowedFourthSwornForPlayer.updatedRelationships.single().bond)

        // NPC sworn cap re-validation still prevents NPC from exceeding 3 sworn siblings
        val npcWithThreeSworn = mapOf(
            HeroPair.of(HeroId("hero_npc4"), HeroId("s1")) to Relationship(HeroPair.of(HeroId("hero_npc4"), HeroId("s1")), bond = BondType.SWORN_BOND),
            HeroPair.of(HeroId("hero_npc4"), HeroId("s2")) to Relationship(HeroPair.of(HeroId("hero_npc4"), HeroId("s2")), bond = BondType.SWORN_BOND),
            HeroPair.of(HeroId("hero_npc4"), HeroId("s3")) to Relationship(HeroPair.of(HeroId("hero_npc4"), HeroId("s3")), bond = BondType.SWORN_BOND),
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
                    bond = BondType.SPOUSE,
                ),
            ),
            gameDay = 1000,
            monthIndex = 2000,
        )
        assertEquals(BondType.SPOUSE, acceptedSecondSpouse.updatedRelationships.single().bond)
    }

    @Test
    fun replyRechecksCurrentEvidenceAndAllowsOnlyFreshOfferAfterClearance() {
        val processor = PlayerDecisionProcessor(random = Random(1), nextCommandId = { CommandId("cmd-ok") })
        val player = HeroId("player")
        val npc = HeroId("npc")
        val pair = HeroPair.of(player, npc)
        val ctx = PendingChoiceContext.Proposal(CommandId("cmd-offer-1"), ProposalKind.MARRY, npc, "NPC", effectivePoints = 1200, totalCompat = 24)
        val rels = mapOf(pair to Relationship(pair, metrics = RelationMetrics(favor = 1200)))

        val directBloodEvidence = PreparedFamilyEvidence.prepare(
            "c", 101,
            listOf(
                FamilyEvidenceEdgeEntity(
                    campaignKey = "c", ownerId = player.value, targetId = npc.value,
                    source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS,
                    role = FamilyEdgeRole.FATHER, observedDay = 101,
                ),
            ),
        )
        val directBloodWithdrawn = processor.process(
            context = ctx,
            choiceIndex = 0,
            playerHeroId = player,
            relationships = rels,
            gameDay = 101,
            monthIndex = 200,
            familyEvidence = directBloodEvidence,
        )
        assertTrue(directBloodWithdrawn.withdrawn)
        assertTrue(directBloodWithdrawn.commands.isEmpty())

        val clearedEvidence = PreparedFamilyEvidence.prepare(
            "c", 102,
            listOf(
                FamilyEvidenceEdgeEntity(
                    campaignKey = "c", ownerId = player.value, targetId = "p1",
                    source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS,
                    role = FamilyEdgeRole.FATHER, observedDay = 101, endedDay = 102,
                ),
            ),
        )
        val freshCtx = ctx.copy(commandId = CommandId("cmd-offer-2"))
        val accepted = processor.process(
            context = freshCtx,
            choiceIndex = 0,
            playerHeroId = player,
            relationships = rels,
            gameDay = 102,
            monthIndex = 200,
            familyEvidence = clearedEvidence,
        )
        assertEquals(false, accepted.withdrawn)
        assertEquals(BondType.SPOUSE, accepted.updatedRelationships.single().bond)
    }
}
