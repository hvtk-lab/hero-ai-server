package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.command.PromptPlayerChoiceCommand
import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.hero.HeroStats
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationStage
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
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityCalculator
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SwornBrotherhoodHandlerTest {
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
                    type = RelationType.FRIEND,
                    metrics = RelationMetrics(favor = 1250),
                    compatibility = DynamicCompatibility(battle = 9, social = 3),
                ),
            ),
            playerHeroId = null,
        )

        // A reverse-only native tie must suppress an otherwise eligible oath.
        for (tie in listOf(SpecialRelationType.BROTHER, SpecialRelationType.SWORN_BOND, SpecialRelationType.SPOUSE)) {
            val blocked = evaluate(b.copy(nativeSocial = NativeSocialSnapshot(specialRelations = mapOf(a.heroId to tie))))
            assertTrue(blocked.commands.isEmpty())
            assertTrue(blocked.updatedRelationships.isEmpty())
            assertTrue(blocked.memories.isEmpty())
        }
        val result = evaluate(b)
        val updated = result.updatedRelationships.single()
        assertEquals(RelationType.SWORN_BOND, updated.type)
        val setCmd = result.commands.filterIsInstance<SetRelationCommand>().single()
        assertEquals(BondType.SWORN_BOND, setCmd.relation)
        assertEquals(1, result.memories.size)
    }

    @Test
    fun npcToPlayerSwornTriggersDeterministicallyAtExactThresholdAndRejectsBelow() {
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
            stats = HeroStats(valor = 90),
        )
        val npc = HeroSnapshot(
            heroId = HeroId("hero_npc"),
            name = "NPC",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 24,
            stats = HeroStats(valor = 90),
        )
        val pair = HeroPair.of(player.heroId, npc.heroId)
        val baseCompat = CompatibilityCalculator.evaluate(player, npc).score

        fun runAt(points: Int, targetCompat: Int) = processor.process(
            event = DayTickEvent(
                GameDate(191, 6, 1),
                listOf(player, npc.copy(nativePlayerMetrics = RelationMetrics(favor = points))),
            ),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    type = RelationType.FRIEND,
                    metrics = RelationMetrics(favor = points),
                    compatibility = DynamicCompatibility(social = (targetCompat - baseCompat).coerceIn(-10, 6)),
                ),
            ),
            playerHeroId = player.heroId,
        )

        assertTrue(runAt(points = 1099, targetCompat = 24).commands.isEmpty())
        assertTrue(runAt(points = 1100, targetCompat = 23).commands.isEmpty())

        val atBoundary = runAt(points = 1100, targetCompat = 24)
        assertIs<PromptPlayerChoiceCommand>(atBoundary.commands.single())
        val proposal = assertIs<PendingChoiceContext.Proposal>(atBoundary.pendingChoices.single())
        assertEquals(ProposalKind.SWORN, proposal.kind)
    }

    @Test
    fun npcToNpcSwornUses1000PointsAnd20CompatAndSetsCooldownOnMissedRoll() {
        val faction = FactionId("shu")
        val a = HeroSnapshot(
            heroId = HeroId("hero_a"),
            name = "Hero A",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 25,
            stats = HeroStats(valor = 90),
        )
        val b = HeroSnapshot(
            heroId = HeroId("hero_b"),
            name = "Hero B",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 24,
            stats = HeroStats(valor = 90),
        )
        val pair = HeroPair.of(a.heroId, b.heroId)
        val baseCompat = CompatibilityCalculator.evaluate(a, b).score
        val date = GameDate(191, 7, 1)

        fun runWith(random: Random, points: Int, targetCompat: Int) = MonthlyMajorEventsProcessor(
            random = random,
            nextCommandId = { CommandId("cmd-1") },
        ).process(
            event = DayTickEvent(date, listOf(a, b)),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    type = RelationType.FRIEND,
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

        assertTrue(runWith(passingRandom, points = 999, targetCompat = 20).commands.isEmpty())
        assertTrue(runWith(passingRandom, points = 1000, targetCompat = 19).commands.isEmpty())
        assertEquals(
            RelationType.SWORN_BOND,
            runWith(passingRandom, points = 1000, targetCompat = 20).updatedRelationships.single().type,
        )

        val missed = runWith(failingRandom, points = 1000, targetCompat = 20)
        assertTrue(missed.commands.isEmpty())
        val updated = missed.updatedRelationships.single()
        assertEquals(RelationType.FRIEND, updated.type)
        assertEquals(date.inWholeMonths + BondRules.REJECTION_COOLDOWN_MONTHS, updated.cooldownUntilMonthIndex)
    }

    @Test
    fun swornBrotherhoodBlockedForNativeLoverEvenWhenRelationshipTypeIsUnsynced() {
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
        )
        val npc = HeroSnapshot(
            heroId = HeroId("hero_lover"),
            name = "Lover",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = 24,
            stats = HeroStats(valor = 90),
            nativeSocial = NativeSocialSnapshot(
                playerRelationship = NativePlayerRelationship(
                    NativeRelationStage(RelationStage.LOVER),
                    NativeRelationLevel(RelationLevel.BONDED),
                    NativePlayerMetrics(1200, 0, 0, 0),
                    1200,
                ),
            ),
            nativePlayerMetrics = RelationMetrics(favor = 1200),
        )
        val pair = HeroPair.of(player.heroId, npc.heroId)
        val baseCompat = CompatibilityCalculator.evaluate(player, npc).score

        val playerResult = processor.process(
            event = DayTickEvent(GameDate(191, 6, 1), listOf(player, npc)),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    type = RelationType.FRIEND,
                    metrics = RelationMetrics(favor = 1200),
                    compatibility = DynamicCompatibility(social = (24 - baseCompat).coerceIn(-10, 6)),
                ),
            ),
            playerHeroId = player.heroId,
            playerBondsSynced = true,
        )
        assertTrue(playerResult.commands.isEmpty())
        assertTrue(playerResult.pendingChoices.isEmpty())

        val other = npc.copy(heroId = HeroId("hero_other"), nativeSocial = NativeSocialSnapshot(specialRelations = mapOf(HeroId("hero_a") to SpecialRelationType.LOVER)))
        val heroA = player.copy(heroId = HeroId("hero_a"))
        val npcPair = HeroPair.of(heroA.heroId, other.heroId)
        val npcResult = processor.process(
            event = DayTickEvent(GameDate(191, 6, 1), listOf(heroA, other)),
            existingRelationships = mapOf(
                npcPair to Relationship(
                    pair = npcPair,
                    type = RelationType.FRIEND,
                    metrics = RelationMetrics(favor = 1200),
                    compatibility = DynamicCompatibility(social = (20 - baseCompat).coerceIn(-10, 6)),
                ),
            ),
            playerHeroId = null,
        )
        assertTrue(npcResult.commands.isEmpty())
        assertTrue(npcResult.updatedRelationships.isEmpty())
    }

    @Test
    fun swornBrotherhoodBlockedForPlayerMarkedCrushButAllowedForNpcToNpc() {
        val alwaysPassRandom = object : Random() {
            override fun nextBits(bitCount: Int): Int = 0
            override fun nextInt(until: Int): Int = 0
        }
        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = alwaysPassRandom,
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
        )
        // Same gender bypasses romance so SwornBrotherhoodHandler is directly exercised.
        val crushNpc = HeroSnapshot(
            heroId = HeroId("hero_crush"),
            name = "Crush",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 25,
            stats = HeroStats(valor = 90),
            nativePlayerMetrics = RelationMetrics(favor = 1200),
        )
        val playerPair = HeroPair.of(player.heroId, crushNpc.heroId)
        val baseCompat = CompatibilityCalculator.evaluate(player, crushNpc).score
        val playerRel = mapOf(
            playerPair to Relationship(
                pair = playerPair,
                type = RelationType.FRIEND,
                metrics = RelationMetrics(favor = 1200),
                compatibility = DynamicCompatibility(social = (24 - baseCompat).coerceIn(-10, 6)),
            ),
        )

        // Control: unmarked NPC proposes sworn brotherhood to the player.
        val control = processor.process(
            event = DayTickEvent(GameDate(191, 6, 1), listOf(player, crushNpc)),
            existingRelationships = playerRel,
            playerHeroId = player.heroId,
            playerBondsSynced = true,
        )
        assertEquals(1, control.pendingChoices.size)

        // Blocked when NPC is in markedCrushes.
        val blockedByMarked = processor.process(
            event = DayTickEvent(GameDate(191, 6, 1), listOf(player, crushNpc)),
            existingRelationships = playerRel,
            playerHeroId = player.heroId,
            playerBondsSynced = true,
            markedCrushes = setOf(crushNpc.heroId),
        )
        assertTrue(blockedByMarked.commands.isEmpty())
        assertTrue(blockedByMarked.pendingChoices.isEmpty())

        // Blocked when HeroSnapshot.isPlayerCrush is true.
        val blockedBySnapshotFlag = processor.process(
            event = DayTickEvent(GameDate(191, 6, 1), listOf(player, crushNpc.copy(isPlayerCrush = true))),
            existingRelationships = playerRel,
            playerHeroId = player.heroId,
            playerBondsSynced = true,
        )
        assertTrue(blockedBySnapshotFlag.commands.isEmpty())
        assertTrue(blockedBySnapshotFlag.pendingChoices.isEmpty())

        // NPC-to-NPC sworn brotherhood is still allowed even when one NPC is the player's marked crush.
        val otherNpc = crushNpc.copy(heroId = HeroId("hero_ally"), name = "Ally", nativePlayerMetrics = RelationMetrics())
        val npcPair = HeroPair.of(crushNpc.heroId, otherNpc.heroId)
        val npcBaseCompat = CompatibilityCalculator.evaluate(crushNpc, otherNpc).score
        val npcResult = processor.process(
            event = DayTickEvent(GameDate(191, 6, 1), listOf(player, crushNpc, otherNpc)),
            existingRelationships = mapOf(
                npcPair to Relationship(
                    pair = npcPair,
                    type = RelationType.FRIEND,
                    metrics = RelationMetrics(favor = 1200),
                    compatibility = DynamicCompatibility(social = (20 - npcBaseCompat).coerceIn(-10, 6)),
                ),
            ),
            playerHeroId = player.heroId,
            playerBondsSynced = true,
            markedCrushes = setOf(crushNpc.heroId),
        )
        assertEquals(RelationType.SWORN_BOND, npcResult.updatedRelationships.single().type)
    }
}
