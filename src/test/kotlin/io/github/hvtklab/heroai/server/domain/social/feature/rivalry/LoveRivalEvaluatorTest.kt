package io.github.hvtklab.heroai.server.domain.social.feature.rivalry

import io.github.hvtklab.heroai.contract.bridge.command.PromptPlayerChoiceCommand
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
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MonthlyMajorEventsProcessor
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.RivalContestMode
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class LoveRivalEvaluatorTest {
    @Test
    fun emitsLoveRivalChoiceWhenNpcTargetsPlayersSharedCrush() {
        var seq = 0
        val draws = mutableListOf<Int>()
        val processor = MonthlyMajorEventsProcessor(
            random = object : Random() {
                override fun nextBits(bitCount: Int): Int = error("Unexpected random draw")
                override fun nextInt(until: Int): Int {
                    draws += until
                    return 0
                }
            },
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val faction = FactionId("han")
        val player = HeroSnapshot(
            heroId = HeroId("hero_player"),
            name = "Player",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 25,
            stats = HeroStats(valor = 95, charm = 90),
        )
        val suitor = HeroSnapshot(
            heroId = HeroId("hero_lubu"),
            name = "Lu Bu",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 28,
            stats = HeroStats(valor = 100, charm = 70),
            traits = listOf("LikeWine"),
        )
        val crush = HeroSnapshot(
            heroId = HeroId("hero_diaochan"),
            name = "Diao Chan",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = 20,
            isCivil = true,
            stats = HeroStats(intelligence = 88, charm = 98),
            traits = listOf("LikeWine"),
            nativePlayerMetrics = RelationMetrics(favor = 650),
        )
        val rivalPair = HeroPair.of(suitor.heroId, crush.heroId)
        fun evaluate(pending: List<PendingChoiceContext>) = processor.process(
            activePendingChoices = pending,
            event = DayTickEvent(GameDate(192, 3, 1), listOf(player, suitor, crush)),
            existingRelationships = mapOf(
                rivalPair to Relationship(
                    pair = rivalPair,
                    type = HeroRelationType.CLOSE_FRIEND,
                    metrics = RelationMetrics(favor = 900),
                    compatibility = DynamicCompatibility(social = 4),
                ),
            ),
            playerHeroId = player.heroId,
        )

        val result = evaluate(emptyList())
        val prompt = assertIs<PromptPlayerChoiceCommand>(result.commands.single())
        assertEquals(4, prompt.choices.size)
        assertEquals("social.rival.choice.reject", prompt.choices[3].templateKey)
        val ctx = assertIs<PendingChoiceContext.LoveRival>(result.pendingChoices.single())
        assertEquals(RivalContestMode.DUEL, ctx.contestMode)
        assertEquals(suitor.heroId, ctx.suitorId)
        assertEquals(crush.heroId, ctx.crushId)
        val duplicate = evaluate(listOf(ctx))
        assertEquals(emptyList(), duplicate.pendingChoices)
        assertEquals(emptyList(), duplicate.commands)
        // Two candidates per pass, including the native player bond. Shuffle only, no nextInt(100).
        assertEquals(listOf(2, 2), draws)
    }

    @Test
    fun playerMarkedCrushInterceptsEvenWithZeroFavorAndUnknownPlayerGender() {
        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = object : Random() {
                override fun nextBits(bitCount: Int): Int = error("Unexpected random draw")
                override fun nextInt(until: Int): Int = 0
            },
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val faction = FactionId("han")
        val player = HeroSnapshot(
            heroId = HeroId("hero_player"),
            name = "Player",
            factionId = faction,
            gender = HeroGender.UNKNOWN,
            age = 25,
            stats = HeroStats(valor = 90),
        )
        val suitor = HeroSnapshot(
            heroId = HeroId("hero_lubu"),
            name = "Lu Bu",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 28,
            stats = HeroStats(valor = 100),
            traits = listOf("LikeWine"),
        )
        val crush = HeroSnapshot(
            heroId = HeroId("hero_diaochan"),
            name = "Diao Chan",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = 20,
            isCivil = true,
            stats = HeroStats(intelligence = 88, charm = 98),
            traits = listOf("LikeWine"),
            nativePlayerMetrics = RelationMetrics(),
            playerRelation = HeroRelationType.STRANGER,
        )
        val rivalPair = HeroPair.of(suitor.heroId, crush.heroId)
        val relationships = mapOf(
            rivalPair to Relationship(
                pair = rivalPair,
                type = HeroRelationType.CLOSE_FRIEND,
                metrics = RelationMetrics(favor = 900),
                compatibility = DynamicCompatibility(social = 4),
            ),
        )

        val unmarked = processor.process(
            event = DayTickEvent(GameDate(192, 3, 1), listOf(player, suitor, crush)),
            existingRelationships = relationships,
            playerHeroId = player.heroId,
            markedCrushes = emptySet(),
        )
        assertEquals(0, unmarked.pendingChoices.size)

        val marked = processor.process(
            event = DayTickEvent(GameDate(192, 4, 1), listOf(player, suitor, crush)),
            existingRelationships = relationships,
            playerHeroId = player.heroId,
            markedCrushes = setOf(crush.heroId),
        )
        val prompt = assertIs<PromptPlayerChoiceCommand>(marked.commands.single())
        assertEquals(4, prompt.choices.size)
        val ctx = assertIs<PendingChoiceContext.LoveRival>(marked.pendingChoices.single())
        assertEquals(crush.heroId, ctx.crushId)
        assertEquals(suitor.heroId, ctx.suitorId)
    }
}
