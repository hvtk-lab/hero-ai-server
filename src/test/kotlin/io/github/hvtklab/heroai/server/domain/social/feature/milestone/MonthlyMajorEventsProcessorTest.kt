package io.github.hvtklab.heroai.server.domain.social.feature.milestone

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
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MonthlyMajorEventsProcessorTest {
    @Test
    fun shufflesCandidatesOnceBeforeRollingForEachOath() {
        val rolls = mutableListOf<Int>()
        val random = object : Random() {
            override fun nextBits(bitCount: Int): Int = error("Unexpected random draw")
            override fun nextInt(until: Int): Int {
                rolls += until
                return 0
            }
        }
        val heroes = (1..4).map {
            HeroSnapshot(
                heroId = HeroId("hero_$it"), name = "Officer $it", age = 25,
                gender = HeroGender.MALE, factionId = FactionId("shu"),
                stats = HeroStats(valor = 90), traits = listOf("LikeWine"),
            )
        }
        val pairs = heroes.chunked(2).map { (a, b) -> HeroPair.of(a.heroId, b.heroId) }
        val bonds = pairs.associateWith {
            Relationship(it, HeroRelationType.CLOSE_FRIEND, RelationMetrics(favor = 1250),
                DynamicCompatibility(battle = 9, social = 3))
        }
        val result = MonthlyMajorEventsProcessor(random).process(
            DayTickEvent(GameDate(190, 6, 1), heroes), bonds, playerHeroId = null,
        )
        assertEquals(listOf(2, 100, 100), rolls)
        assertEquals(pairs.reversed(), result.updatedRelationships.map { it.pair })
    }

    @Test
    fun emitsPlayerProposalChoiceWhenNpcProposesToPlayer() {
        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = Random(1),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val faction = FactionId("shu")
        val player = HeroSnapshot(
            heroId = HeroId("hero_player"),
            name = "Player",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 26,
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine"),
        )
        val npc = HeroSnapshot(
            heroId = HeroId("hero_zhaoyun"),
            name = "Zhao Yun",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 24,
            stats = HeroStats(valor = 96),
            traits = listOf("LikeWine"),
            nativePlayerMetrics = RelationMetrics(favor = 1300),
        )
        val pair = HeroPair.of(player.heroId, npc.heroId)
        val result = processor.process(
            event = DayTickEvent(GameDate(191, 7, 1), listOf(player, npc)),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    type = HeroRelationType.CLOSE_FRIEND,
                    metrics = RelationMetrics(favor = 1300),
                    compatibility = DynamicCompatibility(battle = 9, social = 3),
                ),
            ),
            playerHeroId = player.heroId,
        )

        assertIs<PromptPlayerChoiceCommand>(result.commands.single())
        val proposal = assertIs<PendingChoiceContext.Proposal>(result.pendingChoices.single())
        assertEquals(ProposalKind.SWORN, proposal.kind)
        assertEquals(npc.heroId, proposal.npcId)
    }

    @Test
    fun romanceRejectionCooldownPreventsSameMonthSwornBrotherhood() {
        val failingRollRandom = object : Random() {
            override fun nextBits(bitCount: Int): Int = 0
            override fun nextInt(until: Int): Int = until - 1
        }
        val processor = MonthlyMajorEventsProcessor(
            random = failingRollRandom,
            nextCommandId = { CommandId("cmd-1") },
        )
        val faction = FactionId("shu")
        val male = HeroSnapshot(
            heroId = HeroId("hero_m"),
            name = "Male",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 25,
            stats = HeroStats(charm = 50),
            traits = listOf("LikeWine"),
        )
        val female = HeroSnapshot(
            heroId = HeroId("hero_f"),
            name = "Female",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = 23,
            stats = HeroStats(charm = 90),
            traits = listOf("LikeWine"),
        )
        val pair = HeroPair.of(male.heroId, female.heroId)
        val date = GameDate(191, 6, 1)
        val result = processor.process(
            event = DayTickEvent(date, listOf(male, female)),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    type = HeroRelationType.CLOSE_FRIEND,
                    metrics = RelationMetrics(favor = 1200),
                    compatibility = DynamicCompatibility(battle = 9, social = 4),
                ),
            ),
            playerHeroId = null,
        )

        assertTrue(result.commands.isEmpty())
        val updated = result.updatedRelationships.single()
        assertEquals(HeroRelationType.CLOSE_FRIEND, updated.type)
        assertEquals(date.inWholeMonths + MonthlyMajorEventsProcessor.REJECTION_COOLDOWN_MONTHS, updated.cooldownUntilMonthIndex)
    }
}
