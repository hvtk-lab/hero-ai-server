package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.command.PromptPlayerChoiceCommand
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.hero.HeroStats
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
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

class MarriageHandlerTest {
    @Test
    fun npcConfessionAndMarriageRespectAgeAndGenderAndProgressToSpouse() {
        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = Random(1),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val faction = FactionId("wu")
        val suitor = HeroSnapshot(
            heroId = HeroId("hero_zhouyu"),
            name = "Zhou Yu",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 24,
            isCivil = true,
            stats = HeroStats(intelligence = 96, charm = 95),
            traits = listOf("LikeWine"),
        )
        val target = HeroSnapshot(
            heroId = HeroId("hero_xiaoqiao"),
            name = "Xiao Qiao",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = 20,
            stats = HeroStats(valor = 85, charm = 95),
            traits = listOf("LikeWine"),
        )
        val pair = HeroPair.of(suitor.heroId, target.heroId)

        val confessionResult = processor.process(
            event = DayTickEvent(GameDate(194, 4, 1), listOf(suitor, target)),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    metrics = RelationMetrics(favor = 950),
                    compatibility = DynamicCompatibility(social = 4),
                ),
            ),
            playerHeroId = null,
        )
        val lovers = confessionResult.updatedRelationships.single()
        assertEquals(SpecialRelationType.BELOVED, lovers.specialRole)
        assertEquals(950 + 80, lovers.metrics.total)

        val marriageResult = processor.process(
            event = DayTickEvent(GameDate(194, 5, 1), listOf(suitor, target)),
            existingRelationships = mapOf(pair to lovers.withBothStances(metrics = RelationMetrics(favor = 1200))),
            playerHeroId = null,
        )
        val spouses = marriageResult.updatedRelationships.single()
        assertEquals(SpecialRelationType.SPOUSE, spouses.specialRole)
        assertTrue(spouses.metrics.total >= 1100)
    }

    @Test
    fun femalePlayerCanReceiveMultipleMarriageProposalsPolyandry() {
        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = Random(1),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val faction = FactionId("shu")
        val femalePlayer = HeroSnapshot(
            heroId = HeroId("hero_player_f"),
            name = "Female Player",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = 24,
            stats = HeroStats(charm = 95),
            traits = listOf("LikeWine"),
        )
        val husband1 = HeroSnapshot(
            heroId = HeroId("hero_husband1"),
            name = "Husband 1",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 26,
            nativeSocial = NativeSocialSnapshot(specialRelations = mapOf(HeroId("hero_player") to SpecialRelationType.SPOUSE)),
        )
        val suitor2 = HeroSnapshot(
            heroId = HeroId("hero_husband2"),
            name = "Suitor 2",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 25,
            stats = HeroStats(charm = 95),
            traits = listOf("LikeWine"),
            nativePlayerMetrics = RelationMetrics(favor = 1300),
        )

        val result = processor.process(
            event = DayTickEvent(GameDate(193, 9, 1), listOf(femalePlayer, husband1, suitor2)),
            existingRelationships = mapOf(
                HeroPair.of(femalePlayer.heroId, husband1.heroId) to Relationship(
                    pair = HeroPair.of(femalePlayer.heroId, husband1.heroId),
                    specialRole = SpecialRelationType.SPOUSE,
                    metrics = RelationMetrics(favor = 1200),
                ),
            ),
            playerHeroId = femalePlayer.heroId,
        )

        val prompt = result.commands.filterIsInstance<PromptPlayerChoiceCommand>().single()
        assertTrue(prompt.title.fallbackText?.contains("Marriage Proposal") == true)
        assertTrue(prompt.description.fallbackText?.contains("Suitor 2") == true)
    }

    @Test
    fun npcToPlayerMarriageTriggersDeterministicallyAtExactThresholdAndRejectsBelow() {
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
            stats = HeroStats(charm = 95),
        )
        val pair = HeroPair.of(player.heroId, npc.heroId)
        val baseCompat = CompatibilityCalculator.evaluate(player, npc).score

        fun runAt(role: SpecialRelationType?, points: Int, targetCompat: Int) = processor.process(
            event = DayTickEvent(
                GameDate(194, 6, 1),
                listOf(player, npc.copy(nativePlayerMetrics = RelationMetrics(favor = points))),
            ),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    specialRole = role,
                    metrics = RelationMetrics(favor = points),
                    compatibility = DynamicCompatibility(social = (targetCompat - baseCompat).coerceIn(-10, 6)),
                ),
            ),
            playerHeroId = player.heroId,
        )

        assertTrue(runAt(SpecialRelationType.LOVER, points = 1099, targetCompat = 28).commands.isEmpty())
        assertTrue(runAt(SpecialRelationType.LOVER, points = 1100, targetCompat = 27).commands.isEmpty())

        val loverAtBoundary = runAt(SpecialRelationType.LOVER, points = 1100, targetCompat = 28)
        assertIs<PromptPlayerChoiceCommand>(loverAtBoundary.commands.single())
        assertEquals(
            ProposalKind.MARRY,
            assertIs<PendingChoiceContext.Proposal>(loverAtBoundary.pendingChoices.single()).kind,
        )

        // A1: non-lovers below 1150 confess first; >= 1150 can propose marriage directly.
        val closeFriendAt1100 = runAt(null, points = 1100, targetCompat = 28)
        assertEquals(
            ProposalKind.CONFESS,
            assertIs<PendingChoiceContext.Proposal>(closeFriendAt1100.pendingChoices.single()).kind,
        )

        val closeFriendAt1150 = runAt(null, points = 1150, targetCompat = 28)
        assertEquals(
            ProposalKind.MARRY,
            assertIs<PendingChoiceContext.Proposal>(closeFriendAt1150.pendingChoices.single()).kind,
        )
    }

    @Test
    fun npcToNpcMarriageUses1000PointsAnd24CompatAndSetsCooldownOnMissedRoll() {
        assertTrue(MarriageHandler.eligible(points = 1000, compatibility = 24))
        assertFalse(MarriageHandler.eligible(points = 999, compatibility = 24))
        assertFalse(MarriageHandler.eligible(points = 1000, compatibility = 23))

        val faction = FactionId("wu")
        val suitor = HeroSnapshot(
            heroId = HeroId("hero_suitor"),
            name = "Suitor",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 26,
            stats = HeroStats(charm = 85),
        )
        val target = HeroSnapshot(
            heroId = HeroId("hero_target"),
            name = "Target",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = 22,
            stats = HeroStats(charm = 85),
        )
        val pair = HeroPair.of(suitor.heroId, target.heroId)
        val baseCompat = CompatibilityCalculator.evaluate(suitor, target).score
        val date = GameDate(194, 7, 1)

        fun runWith(random: Random, points: Int, targetCompat: Int) = MonthlyMajorEventsProcessor(
            random = random,
            nextCommandId = { CommandId("cmd-1") },
        ).process(
            event = DayTickEvent(date, listOf(suitor, target)),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    specialRole = SpecialRelationType.LOVER,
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

        assertTrue(runWith(passingRandom, points = 999, targetCompat = 28).commands.isEmpty())
        assertTrue(runWith(passingRandom, points = 1000, targetCompat = 23).commands.isEmpty())
        assertTrue(runWith(passingRandom, points = 1100, targetCompat = 21).commands.isEmpty())
        assertEquals(
            SpecialRelationType.SPOUSE,
            runWith(passingRandom, points = 1100, targetCompat = 24).updatedRelationships.single().specialRole,
        )

        val missed = runWith(failingRandom, points = 1100, targetCompat = 24)
        assertTrue(missed.commands.isEmpty())
        val updated = missed.updatedRelationships.single()
        assertEquals(SpecialRelationType.LOVER, updated.specialRole)
        assertEquals(date.inWholeMonths + BondRules.REJECTION_COOLDOWN_MONTHS, updated.cooldownUntilMonthIndex)
    }
}
