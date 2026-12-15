package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.bridge.command.PromptPlayerChoiceCommand
import io.github.hvtklab.heroai.contract.bridge.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.bridge.event.DayTickEvent
import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.bridge.event.HeroStats
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.HeroGender
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityCalculator
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ConfessionHandlerTest {
    @Test
    fun closeFriendWithHighPointsAndMidCompatCanStillConfess() {
        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = Random(1),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val faction = FactionId("wu")
        val suitor = HeroSnapshot(
            heroId = HeroId("hero_suitor_mid"),
            name = "Suitor",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 24,
            stats = HeroStats(charm = 90),
            traits = listOf("LikeWine"),
        )
        val target = HeroSnapshot(
            heroId = HeroId("hero_target_mid"),
            name = "Target",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = 22,
            stats = HeroStats(charm = 90),
            traits = listOf("LikeWine"),
        )
        val pair = HeroPair.of(suitor.heroId, target.heroId)
        val baseCompat = CompatibilityCalculator.evaluate(suitor, target).score
        val dynamicSocial = (16 - baseCompat).coerceIn(-10, 6)
        val result = processor.process(
            event = DayTickEvent(GameDate(193, 4, 1), listOf(suitor, target)),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    type = HeroRelationType.CLOSE_FRIEND,
                    metrics = RelationMetrics(favor = 1100),
                    compatibility = DynamicCompatibility(social = dynamicSocial),
                ),
            ),
            playerHeroId = null,
        )

        val updated = result.updatedRelationships.single()
        assertEquals(HeroRelationType.LOVER, updated.type)
        val setCmd = result.commands.filterIsInstance<SetRelationCommand>().single()
        assertEquals(HeroRelationType.LOVER, setCmd.relationType)
    }

    @Test
    fun npcToPlayerConfessionTriggersDeterministicallyAtExactThresholdAndRejectsBelow() {
        var seq = 0
        val failingRollRandom = object : Random() {
            override fun nextBits(bitCount: Int): Int = 0
            override fun nextInt(until: Int): Int = until - 1
        }
        val processor = MonthlyMajorEventsProcessor(
            random = failingRollRandom,
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val faction = FactionId("wu")
        val player = HeroSnapshot(
            heroId = HeroId("hero_player"),
            name = "Player",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 24,
            stats = HeroStats(charm = 50),
        )
        val npc = HeroSnapshot(
            heroId = HeroId("hero_npc"),
            name = "NPC",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = 22,
            stats = HeroStats(charm = 90),
        )
        val pair = HeroPair.of(player.heroId, npc.heroId)
        val baseCompat = CompatibilityCalculator.evaluate(player, npc).score

        fun runAt(points: Int, targetCompat: Int) = processor.process(
            event = DayTickEvent(
                GameDate(193, 4, 1),
                listOf(player, npc.copy(nativePlayerMetrics = RelationMetrics(favor = points))),
            ),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    type = HeroRelationType.CLOSE_FRIEND,
                    metrics = RelationMetrics(favor = points),
                    compatibility = DynamicCompatibility(social = (targetCompat - baseCompat).coerceIn(-10, 6)),
                ),
            ),
            playerHeroId = player.heroId,
        )

        val belowPoints = runAt(points = 699, targetCompat = 20)
        assertTrue(belowPoints.commands.isEmpty())
        assertTrue(belowPoints.pendingChoices.isEmpty())

        val belowCompat = runAt(points = 700, targetCompat = 19)
        assertTrue(belowCompat.commands.isEmpty())
        assertTrue(belowCompat.pendingChoices.isEmpty())

        val atBoundary = runAt(points = 700, targetCompat = 20)
        assertIs<PromptPlayerChoiceCommand>(atBoundary.commands.single())
        val proposal = assertIs<PendingChoiceContext.Proposal>(atBoundary.pendingChoices.single())
        assertEquals(ProposalKind.CONFESS, proposal.kind)
        assertEquals(npc.heroId, proposal.npcId)
    }

    @Test
    fun npcToPlayerNonLoverAt1050PointsAnd24CompatFallsBackToConfession() {
        var seq = 0
        val failingRollRandom = object : Random() {
            override fun nextBits(bitCount: Int): Int = 0
            override fun nextInt(until: Int): Int = until - 1
        }
        val processor = MonthlyMajorEventsProcessor(
            random = failingRollRandom,
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val faction = FactionId("shu")
        val player = HeroSnapshot(
            heroId = HeroId("hero_player"),
            name = "Player",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 26,
            stats = HeroStats(charm = 70),
        )
        val npc = HeroSnapshot(
            heroId = HeroId("hero_npc"),
            name = "NPC",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = 24,
            stats = HeroStats(charm = 80),
            nativePlayerMetrics = RelationMetrics(favor = 1050),
        )
        val pair = HeroPair.of(player.heroId, npc.heroId)
        val baseCompat = CompatibilityCalculator.evaluate(player, npc).score

        val result = processor.process(
            event = DayTickEvent(GameDate(193, 5, 1), listOf(player, npc)),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    type = HeroRelationType.CLOSE_FRIEND,
                    metrics = RelationMetrics(favor = 1050),
                    compatibility = DynamicCompatibility(social = (24 - baseCompat).coerceIn(-10, 6)),
                ),
            ),
            playerHeroId = player.heroId,
        )

        val proposal = assertIs<PendingChoiceContext.Proposal>(result.pendingChoices.single())
        assertEquals(ProposalKind.CONFESS, proposal.kind)
    }

    @Test
    fun npcToNpcConfessionUses600PointsAnd16CompatAndSetsCooldownOnMissedRoll() {
        assertTrue(ConfessionHandler.eligible(points = 600, compatibility = 16))
        assertFalse(ConfessionHandler.eligible(points = 599, compatibility = 16))
        assertFalse(ConfessionHandler.eligible(points = 600, compatibility = 15))

        val faction = FactionId("wei")
        val suitor = HeroSnapshot(
            heroId = HeroId("hero_suitor"),
            name = "Suitor",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 25,
            stats = HeroStats(charm = 80),
        )
        val target = HeroSnapshot(
            heroId = HeroId("hero_target"),
            name = "Target",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = 23,
            stats = HeroStats(charm = 80),
        )
        val pair = HeroPair.of(suitor.heroId, target.heroId)
        val baseCompat = CompatibilityCalculator.evaluate(suitor, target).score
        val date = GameDate(193, 6, 1)

        fun runWith(random: Random, points: Int, targetCompat: Int) = MonthlyMajorEventsProcessor(
            random = random,
            nextCommandId = { CommandId("cmd-1") },
        ).process(
            event = DayTickEvent(date, listOf(suitor, target)),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    type = HeroRelationType.CLOSE_FRIEND,
                    metrics = RelationMetrics(favor = points),
                    compatibility = DynamicCompatibility(social = (targetCompat - baseCompat).coerceIn(-10, 6)),
                ),
            ),
            playerHeroId = null,
        )

        val passingRandom = object : Random() {
            override fun nextBits(bitCount: Int): Int = 0
            override fun nextInt(until: Int): Int = 0
        }
        val failingRandom = object : Random() {
            override fun nextBits(bitCount: Int): Int = 0
            override fun nextInt(until: Int): Int = until - 1
        }

        assertTrue(runWith(passingRandom, points = 900, targetCompat = 15).commands.isEmpty())
        assertTrue(runWith(passingRandom, points = 599, targetCompat = 22).commands.isEmpty())
        assertEquals(
            HeroRelationType.LOVER,
            runWith(passingRandom, points = 900, targetCompat = 16).updatedRelationships.single().type,
        )

        val missed = runWith(failingRandom, points = 900, targetCompat = 16)
        assertTrue(missed.commands.isEmpty())
        val updated = missed.updatedRelationships.single()
        assertEquals(HeroRelationType.CLOSE_FRIEND, updated.type)
        assertEquals(date.inWholeMonths + BondRules.REJECTION_COOLDOWN_MONTHS, updated.cooldownUntilMonthIndex)
    }
}
