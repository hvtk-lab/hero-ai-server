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
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.RivalContestMode
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MonthlyMajorEventsProcessorTest {
    @Test
    fun npcSwornBrotherhoodTriggersAtHighPointsAndCompat() {
        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = Random(1),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val faction = FactionId("shu")
        val a = HeroSnapshot(
            heroId = HeroId("hero_a"),
            name = "Hero A",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 25,
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine"),
        )
        val b = HeroSnapshot(
            heroId = HeroId("hero_b"),
            name = "Hero B",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 24,
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine"),
        )
        val pair = HeroPair.of(a.heroId, b.heroId)
        fun evaluate(second: HeroSnapshot) = processor.process(
            event = DayTickEvent(GameDate(190, 6, 1), listOf(a, second)),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    type = HeroRelationType.CLOSE_FRIEND,
                    metrics = RelationMetrics(favor = 1250),
                    compatibility = DynamicCompatibility(battle = 9, social = 3),
                ),
            ),
            playerHeroId = null,
        )

        // A reverse-only native tie must suppress an otherwise eligible oath.
        for (tie in listOf(HeroRelationType.SIBLING, HeroRelationType.SWORN_SIBLING, HeroRelationType.SPOUSE)) {
            val blocked = evaluate(b.copy(nativeRelations = mapOf(a.heroId to tie)))
            assertTrue(blocked.commands.isEmpty())
            assertTrue(blocked.updatedRelationships.isEmpty())
            assertTrue(blocked.memories.isEmpty())
        }
        val result = evaluate(b)
        val updated = result.updatedRelationships.single()
        assertEquals(HeroRelationType.SWORN_SIBLING, updated.type)
        val setCmd = result.commands.filterIsInstance<SetRelationCommand>().single()
        assertEquals(HeroRelationType.SWORN_SIBLING, setCmd.relationType)
        assertEquals(1, result.memories.size)
    }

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
                    type = HeroRelationType.CLOSE_FRIEND,
                    metrics = RelationMetrics(favor = 950),
                    compatibility = DynamicCompatibility(social = 4),
                ),
            ),
            playerHeroId = null,
        )
        val lovers = confessionResult.updatedRelationships.single()
        assertEquals(HeroRelationType.LOVER, lovers.type)
        assertEquals(950 + 80, lovers.metrics.total)

        val marriageResult = processor.process(
            event = DayTickEvent(GameDate(194, 5, 1), listOf(suitor, target)),
            existingRelationships = mapOf(pair to lovers.copy(metrics = RelationMetrics(favor = 1200))),
            playerHeroId = null,
        )
        val spouses = marriageResult.updatedRelationships.single()
        assertEquals(HeroRelationType.SPOUSE, spouses.type)
        assertTrue(spouses.metrics.total >= 1100)
    }

    @Test
    fun emitsLoveRivalChoiceWhenNpcTargetsPlayersSharedCrush() {
        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = Random(1),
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
        val result = processor.process(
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

        val prompt = assertIs<PromptPlayerChoiceCommand>(result.commands.single())
        assertEquals(3, prompt.choices.size)
        val ctx = assertIs<PendingChoiceContext.LoveRival>(result.pendingChoices.single())
        assertEquals(RivalContestMode.DUEL, ctx.contestMode)
        assertEquals(suitor.heroId, ctx.suitorId)
        assertEquals(crush.heroId, ctx.crushId)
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
    fun supportsLoveRivalForFemalePlayerChecksSingleUnderageHeroAndUnionsSwornCap() {
        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = Random(1),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val faction = FactionId("shu")
        val femalePlayer = HeroSnapshot(
            heroId = HeroId("hero_female_player"),
            name = "Player",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = 22,
            stats = HeroStats(intelligence = 96, politics = 90, charm = 92),
        )
        val maleCrush = HeroSnapshot(
            heroId = HeroId("hero_zhaoyun"),
            name = "Zhao Yun",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 24,
            stats = HeroStats(valor = 96, charm = 90),
            traits = listOf("LikeWine"),
            nativePlayerMetrics = RelationMetrics(favor = 700),
        )
        val femaleRival = HeroSnapshot(
            heroId = HeroId("hero_rival"),
            name = "Rival Lady",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = 21,
            isCivil = true,
            stats = HeroStats(intelligence = 95, charm = 85),
            traits = listOf("LikeWine"),
        )
        val rivalPair = HeroPair.of(maleCrush.heroId, femaleRival.heroId)
        val femaleRivalResult = processor.process(
            event = DayTickEvent(GameDate(192, 3, 1), listOf(femalePlayer, maleCrush, femaleRival)),
            existingRelationships = mapOf(
                rivalPair to Relationship(
                    pair = rivalPair,
                    type = HeroRelationType.CLOSE_FRIEND,
                    metrics = RelationMetrics(favor = 950),
                    compatibility = DynamicCompatibility(social = 4),
                ),
            ),
            playerHeroId = femalePlayer.heroId,
        )
        val rivalCtx = assertIs<PendingChoiceContext.LoveRival>(femaleRivalResult.pendingChoices.single())
        assertEquals(femaleRival.heroId, rivalCtx.suitorId)
        assertEquals(maleCrush.heroId, rivalCtx.crushId)

        // Single underage hero with null partner age is blocked from romance and sworn
        val childHero = HeroSnapshot(
            heroId = HeroId("hero_child"),
            name = "Child",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 12,
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine"),
        )
        val unknownAgeHero = HeroSnapshot(
            heroId = HeroId("hero_unknown_age"),
            name = "Unknown Age",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = null,
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine"),
        )
        val childPair = HeroPair.of(childHero.heroId, unknownAgeHero.heroId)
        val underageResult = processor.process(
            event = DayTickEvent(GameDate(192, 4, 1), listOf(childHero, unknownAgeHero)),
            existingRelationships = mapOf(
                childPair to Relationship(
                    pair = childPair,
                    type = HeroRelationType.CLOSE_FRIEND,
                    metrics = RelationMetrics(favor = 1300),
                    compatibility = DynamicCompatibility(battle = 9, social = 4),
                ),
            ),
            playerHeroId = null,
        )
        assertTrue(underageResult.commands.isEmpty())

        // Union of 2 native + 1 organic sworn siblings = 3 -> blocks 4th sworn brotherhood
        val heroWithTwoNative = HeroSnapshot(
            heroId = HeroId("hero_main"),
            name = "Main",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 26,
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine"),
            nativeRelations = mapOf(
                HeroId("native_1") to HeroRelationType.SWORN_SIBLING,
                HeroId("native_2") to HeroRelationType.SWORN_SIBLING,
            ),
        )
        val candidateSworn = HeroSnapshot(
            heroId = HeroId("hero_cand"),
            name = "Candidate",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 25,
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine"),
        )
        val organicPair = HeroPair.of(heroWithTwoNative.heroId, HeroId("organic_3"))
        val candPair = HeroPair.of(heroWithTwoNative.heroId, candidateSworn.heroId)
        val swornCappedResult = processor.process(
            event = DayTickEvent(GameDate(192, 5, 1), listOf(heroWithTwoNative, candidateSworn)),
            existingRelationships = mapOf(
                organicPair to Relationship(organicPair, HeroRelationType.SWORN_SIBLING, RelationMetrics(favor = 1200)),
                candPair to Relationship(
                    pair = candPair,
                    type = HeroRelationType.CLOSE_FRIEND,
                    metrics = RelationMetrics(favor = 1300),
                    compatibility = DynamicCompatibility(battle = 9, social = 4),
                ),
            ),
            playerHeroId = null,
        )
        assertTrue(swornCappedResult.commands.isEmpty())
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
    fun nativePlayerSwornSiblingIsSyncedAndPlayerHasUnlimitedSwornWhileNpcIsCapped() {
        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = Random(1),
            maxSwornSiblings = 1,
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val faction = FactionId("shu")
        val player = HeroSnapshot(
            heroId = HeroId("hero_player"),
            name = "Player",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 28,
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine"),
        )
        val existingSwornNpc = HeroSnapshot(
            heroId = HeroId("hero_sworn_native"),
            name = "Native Sworn",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 27,
            playerRelation = HeroRelationType.SWORN_SIBLING,
            nativePlayerMetrics = RelationMetrics(favor = 1200),
        )
        val uncappedCandidateForPlayer = HeroSnapshot(
            heroId = HeroId("hero_candidate"),
            name = "Candidate",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 25,
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine"),
            nativePlayerMetrics = RelationMetrics(favor = 1300),
        )
        val alreadyCappedNpc = HeroSnapshot(
            heroId = HeroId("hero_capped_npc"),
            name = "Capped NPC",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 26,
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine"),
            nativeRelations = mapOf(HeroId("hero_other_sworn") to HeroRelationType.SWORN_SIBLING),
            nativePlayerMetrics = RelationMetrics(favor = 1300),
        )

        val result = processor.process(
            event = DayTickEvent(
                GameDate(192, 8, 1),
                listOf(player, existingSwornNpc, uncappedCandidateForPlayer, alreadyCappedNpc),
            ),
            existingRelationships = emptyMap(),
            playerHeroId = player.heroId,
        )

        val synced = result.updatedRelationships.first { it.pair == HeroPair.of(player.heroId, existingSwornNpc.heroId) }
        assertEquals(HeroRelationType.SWORN_SIBLING, synced.type)
        val prompts = result.commands.filterIsInstance<PromptPlayerChoiceCommand>()
        assertEquals(1, prompts.size)
        assertTrue(prompts.single().description.fallbackText?.contains("Candidate") == true)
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
            playerRelation = HeroRelationType.SPOUSE,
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
                    type = HeroRelationType.SPOUSE,
                    metrics = RelationMetrics(favor = 1200),
                ),
            ),
            playerHeroId = femalePlayer.heroId,
        )

        val prompt = result.commands.filterIsInstance<PromptPlayerChoiceCommand>().single()
        assertTrue(prompt.title.fallbackText?.contains("Marriage Proposal") == true)
        assertTrue(prompt.description.fallbackText?.contains("Suitor 2") == true)
    }
}
