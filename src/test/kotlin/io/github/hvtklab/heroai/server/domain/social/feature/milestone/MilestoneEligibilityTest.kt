package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.command.PromptPlayerChoiceCommand
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.hero.HeroStats
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerMetrics
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerRelationship
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationLevel
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.model.RelationType
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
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

class MilestoneEligibilityTest {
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
                    type = RelationType.FRIEND,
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
                    type = RelationType.FRIEND,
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
            nativeSocial = NativeSocialSnapshot(
                specialRelations = mapOf(
                    HeroId("native_1") to SpecialRelationType.SWORN_BOND,
                    HeroId("native_2") to SpecialRelationType.SWORN_BOND,
                ),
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
                organicPair to Relationship(organicPair, RelationType.SWORN_BOND, RelationMetrics(favor = 1200)),
                candPair to Relationship(
                    pair = candPair,
                    type = RelationType.FRIEND,
                    metrics = RelationMetrics(favor = 1300),
                    compatibility = DynamicCompatibility(battle = 9, social = 4),
                ),
            ),
            playerHeroId = null,
        )
        assertTrue(swornCappedResult.commands.isEmpty())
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
            nativeSocial = NativeSocialSnapshot(
                playerRelationship = NativePlayerRelationship(
                    NativeRelationStage(RelationStage.BROTHER),
                    NativeRelationLevel(RelationLevel.BONDED),
                    NativePlayerMetrics(1200, 0, 0, 0),
                    1200,
                ),
            ),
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
            nativeSocial = NativeSocialSnapshot(specialRelations = mapOf(HeroId("hero_other_sworn") to SpecialRelationType.SWORN_BOND)),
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
        assertEquals(RelationType.SWORN_BOND, synced.type)
        val prompts = result.commands.filterIsInstance<PromptPlayerChoiceCommand>()
        assertEquals(1, prompts.size)
        assertTrue(prompts.single().description.fallbackText?.contains("Candidate") == true)
    }

    @Test
    fun widowedNpcWithDeceasedSpouseCanConfessWhileLivingSpouseStillBlocks() {
        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = Random(1),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val faction = FactionId("wu")
        val player = HeroSnapshot(
            heroId = HeroId("WJ10028"),
            name = "Lu Su",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 26,
            stats = HeroStats(charm = 90),
            traits = listOf("LikeWine"),
        )
        val deadSunJian = HeroId("WJ10038")
        val livingSpouse = HeroSnapshot(
            heroId = HeroId("WJ_ALIVE_HUSBAND"),
            name = "Alive Husband",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 30,
        )
        val widowedWuGuotai = HeroSnapshot(
            heroId = HeroId("WJ10039"),
            name = "Wu Guotai",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = 28,
            stats = HeroStats(charm = 90),
            traits = listOf("LikeWine"),
            nativePlayerMetrics = RelationMetrics(favor = 950),
            nativeSocial = NativeSocialSnapshot(
                specialRelations = mapOf(deadSunJian to SpecialRelationType.SPOUSE),
            ),
        )
        val marriedLady = HeroSnapshot(
            heroId = HeroId("WJ_MARRIED_LADY"),
            name = "Married Lady",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = 25,
            stats = HeroStats(charm = 90),
            traits = listOf("LikeWine"),
            nativePlayerMetrics = RelationMetrics(favor = 950),
            nativeSocial = NativeSocialSnapshot(
                specialRelations = mapOf(livingSpouse.heroId to SpecialRelationType.SPOUSE),
            ),
        )

        val result = processor.process(
            event = DayTickEvent(
                GameDate(195, 6, 1),
                listOf(player, livingSpouse, widowedWuGuotai, marriedLady),
            ),
            existingRelationships = mapOf(
                HeroPair.of(deadSunJian, widowedWuGuotai.heroId) to Relationship(
                    HeroPair.of(deadSunJian, widowedWuGuotai.heroId),
                    RelationType.SPOUSE,
                    RelationMetrics(favor = 1100),
                ),
                HeroPair.of(player.heroId, widowedWuGuotai.heroId) to Relationship(
                    HeroPair.of(player.heroId, widowedWuGuotai.heroId),
                    RelationType.FRIEND,
                    RelationMetrics(favor = 950),
                    DynamicCompatibility(social = 6),
                ),
                HeroPair.of(player.heroId, marriedLady.heroId) to Relationship(
                    HeroPair.of(player.heroId, marriedLady.heroId),
                    RelationType.FRIEND,
                    RelationMetrics(favor = 950),
                    DynamicCompatibility(social = 6),
                ),
            ),
            playerHeroId = player.heroId,
        )

        val proposal = assertIs<PendingChoiceContext.Proposal>(result.pendingChoices.single())
        assertEquals(widowedWuGuotai.heroId, proposal.npcId)
        assertEquals(ProposalKind.CONFESS, proposal.kind)
    }
}
