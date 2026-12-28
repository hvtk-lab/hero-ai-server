package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.hero.HeroStats
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerMetrics
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerRelationship
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationLevel
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.model.DirectedKinshipEdge
import io.github.hvtklab.heroai.server.domain.social.model.KinshipGraph
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.seeding.nativePlayerBonds
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KinshipGuardTest {
    private val alwaysPassRandom = object : Random() {
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextInt(until: Int): Int = 0
    }

    @Test
    fun blocksSameClanSwornAndStepParentRomanceAndSameBloodPlayerProposal() {
        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = alwaysPassRandom,
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val wei = FactionId("wei")
        val wu = FactionId("wu")

        // 1. Cao Cao <-> Cao Ren: same-clan same-surname (GI100715:曹) -> blocked from sworn
        val caoCao = HeroSnapshot(
            heroId = HeroId("WJ10001"),
            name = "Cao Cao",
            factionId = wei,
            gender = HeroGender.MALE,
            age = 35,
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine"),
            clanIds = listOf("GI100715:曹"),
        )
        val caoRen = HeroSnapshot(
            heroId = HeroId("WJ10031"),
            name = "Cao Ren",
            factionId = wei,
            gender = HeroGender.MALE,
            age = 28,
            stats = HeroStats(valor = 90),
            traits = listOf("LikeWine"),
            clanIds = listOf("GI100715:曹"),
        )
        val caoPair = HeroPair.of(caoCao.heroId, caoRen.heroId)
        val caoResult = processor.process(
            event = DayTickEvent(GameDate(195, 6, 1), listOf(caoCao, caoRen)),
            existingRelationships = mapOf(
                caoPair to Relationship(
                    pair = caoPair,
                    metrics = RelationMetrics(favor = 1300),
                    compatibility = DynamicCompatibility(battle = 9, social = 5),
                ),
            ),
            playerHeroId = null,
        )
        assertTrue(caoResult.commands.isEmpty())
        assertTrue(caoResult.updatedRelationships.isEmpty())

        // 2. Sun Ce <-> widowed Wu Guotai (step-mother via deceased Sun Jian) -> blocked from romance & sworn
        val deadSunJian = HeroId("WJ10038")
        val sunCe = HeroSnapshot(
            heroId = HeroId("WJ10040"),
            name = "Sun Ce",
            factionId = wu,
            gender = HeroGender.MALE,
            age = 22,
            stats = HeroStats(charm = 92),
            traits = listOf("LikeWine"),
            nativeSocial = NativeSocialSnapshot(
                specialRelations = mapOf(deadSunJian to SpecialRelationType.FATHER),
            ),
        )
        val wuGuotai = HeroSnapshot(
            heroId = HeroId("WJ10039"),
            name = "Wu Guotai",
            factionId = wu,
            gender = HeroGender.FEMALE,
            age = 35, // age gap 13 <= 15
            stats = HeroStats(charm = 90),
            traits = listOf("LikeWine"),
            nativeSocial = NativeSocialSnapshot(
                specialRelations = mapOf(deadSunJian to SpecialRelationType.SPOUSE),
            ),
        )
        val sunPair = HeroPair.of(sunCe.heroId, wuGuotai.heroId)
        val stepMotherResult = processor.process(
            event = DayTickEvent(GameDate(197, 6, 1), listOf(sunCe, wuGuotai)),
            existingRelationships = mapOf(
                sunPair to Relationship(
                    pair = sunPair,
                    metrics = RelationMetrics(favor = 1250),
                    compatibility = DynamicCompatibility(battle = 9, social = 5),
                ),
            ),
            playerHeroId = null,
            persistedKinshipEdges = listOf(
                DirectedKinshipEdge(wuGuotai.heroId, deadSunJian, SpecialRelationType.SPOUSE),
                DirectedKinshipEdge(sunCe.heroId, deadSunJian, SpecialRelationType.FATHER),
            ),
        )
        assertTrue(stepMotherResult.commands.isEmpty())
        assertTrue(stepMotherResult.updatedRelationships.isEmpty())

        // 3. Player <-> generated adult child with specialRelations=null but native stage=SAME_BLOOD -> blocked!
        val player = HeroSnapshot(
            heroId = HeroId("hero_player"),
            name = "Player",
            factionId = wu,
            gender = HeroGender.MALE,
            age = 36,
            stats = HeroStats(valor = 90, charm = 90),
            traits = listOf("LikeWine"),
        )
        val generatedChild = HeroSnapshot(
            heroId = HeroId("gen_child_1"),
            name = "Generated Child",
            factionId = wu,
            gender = HeroGender.FEMALE,
            age = 19,
            stats = HeroStats(valor = 90, charm = 90),
            traits = listOf("LikeWine"),
            nativePlayerMetrics = RelationMetrics(favor = 1300),
            nativeSocial = NativeSocialSnapshot(
                playerRelationship = NativePlayerRelationship(
                    stage = NativeRelationStage(RelationStage.SAME_BLOOD),
                    level = NativeRelationLevel(RelationLevel.BONDED),
                    metrics = NativePlayerMetrics(1300, 0, 0, 0),
                    total = 1300,
                ),
                specialRelations = null,
            ),
        )
        val childPair = HeroPair.of(player.heroId, generatedChild.heroId)
        val childResult = processor.process(
            event = DayTickEvent(GameDate(210, 6, 1), listOf(player, generatedChild)),
            existingRelationships = mapOf(
                childPair to Relationship(
                    pair = childPair,
                    metrics = RelationMetrics(favor = 1300),
                    compatibility = DynamicCompatibility(battle = 9, social = 5),
                ),
            ),
            playerHeroId = player.heroId,
            playerBondsSynced = true,
        )
        assertTrue(childResult.commands.isEmpty())
        assertTrue(childResult.pendingChoices.isEmpty())
    }

    @Test
    fun loveRivalNeverTriggersForPlayerSisterSwornSiblingOrSpouse() {
        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = alwaysPassRandom,
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val wu = FactionId("wu")
        val sunQuan = HeroSnapshot(
            heroId = HeroId("WJ10020"),
            name = "Sun Quan",
            factionId = wu,
            gender = HeroGender.MALE,
            age = 24,
            stats = HeroStats(charm = 92),
        )
        val sunShangxiang = HeroSnapshot(
            heroId = HeroId("WJ10030"),
            name = "Sun Shangxiang",
            factionId = wu,
            gender = HeroGender.FEMALE,
            age = 20,
            stats = HeroStats(valor = 85, charm = 92),
            traits = listOf("LikeWine"),
            nativePlayerMetrics = RelationMetrics(favor = 900),
            nativeSocial = NativeSocialSnapshot(
                specialRelations = mapOf(sunQuan.heroId to SpecialRelationType.BROTHER),
            ),
        )
        val liuBei = HeroSnapshot(
            heroId = HeroId("WJ10011"),
            name = "Liu Bei",
            factionId = wu,
            gender = HeroGender.MALE,
            age = 28,
            stats = HeroStats(charm = 95),
            traits = listOf("LikeWine"),
        )
        val pair = HeroPair.of(liuBei.heroId, sunShangxiang.heroId)
        val result = processor.process(
            event = DayTickEvent(GameDate(209, 6, 1), listOf(sunQuan, sunShangxiang, liuBei)),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    metrics = RelationMetrics(favor = 950),
                    compatibility = DynamicCompatibility(social = 5),
                ),
            ),
            playerHeroId = sunQuan.heroId,
            markedCrushes = setOf(sunShangxiang.heroId), // even a stale crush mark must not trigger Love Rival
        )
        assertTrue(result.pendingChoices.none { it is PendingChoiceContext.LoveRival })

        // Sworn sister of player also does not auto-trigger Love Rival
        val swornSister = HeroSnapshot(
            heroId = HeroId("hero_sworn_sis"),
            name = "Sworn Sister",
            factionId = wu,
            gender = HeroGender.FEMALE,
            age = 22,
            stats = HeroStats(charm = 90),
            traits = listOf("LikeWine"),
            nativePlayerMetrics = RelationMetrics(favor = 900),
            nativeSocial = NativeSocialSnapshot(
                specialRelations = mapOf(sunQuan.heroId to SpecialRelationType.SWORN_BOND),
            ),
        )
        val swornTargetPair = HeroPair.of(liuBei.heroId, swornSister.heroId)
        val swornRivalResult = processor.process(
            event = DayTickEvent(GameDate(209, 7, 1), listOf(sunQuan, swornSister, liuBei)),
            existingRelationships = mapOf(
                swornTargetPair to Relationship(
                    pair = swornTargetPair,
                    metrics = RelationMetrics(favor = 950),
                    compatibility = DynamicCompatibility(social = 5),
                ),
            ),
            playerHeroId = sunQuan.heroId,
        )
        assertTrue(swornRivalResult.pendingChoices.none { it is PendingChoiceContext.LoveRival })
    }

    @Test
    fun nativePlayerBondsPreservesBloodRoleAndProposalHandlerRejectsKin() {
        val playerId = HeroId("WJ10001")
        val childId = HeroId("WJ10104")
        val pair = HeroPair.of(playerId, childId)
        val existing = Relationship(
            pair = pair,
            metrics = RelationMetrics(favor = 800),
            specialRole = SpecialRelationType.CHILD,
            stage = RelationStage.SAME_BLOOD,
        )
        val npcWithOmittedSpecial = HeroSnapshot(
            heroId = childId,
            name = "Cao Pi",
            nativeSocial = NativeSocialSnapshot(
                playerRelationship = NativePlayerRelationship(
                    stage = NativeRelationStage(RelationStage.SAME_BLOOD),
                    level = NativeRelationLevel(RelationLevel.GOOD_FRIEND),
                    metrics = NativePlayerMetrics(850, 0, 0, 0),
                    total = 850,
                ),
                specialRelations = null,
            ),
        )
        val synced = nativePlayerBonds(
            heroes = listOf(npcWithOmittedSpecial),
            playerHeroId = playerId,
            working = mapOf(pair to existing),
        ).single()
        assertEquals(SpecialRelationType.CHILD, synced.specialRole)
        assertEquals(RelationStage.SAME_BLOOD, synced.aToB.stage)

        // ProposalDecisionHandler rejects accepting a stale SWORN proposal for same-clan Cao Ren
        val caoRenId = HeroId("WJ10031")
        val handler = ProposalDecisionHandler(maxSwornSiblings = 3, nextCommandId = { CommandId("cmd-1") })
        val graph = KinshipGraph.build(
            persistedClans = mapOf(
                playerId to setOf("GI100715:曹"),
                caoRenId to setOf("GI100715:曹"),
            ),
        )
        val decision = handler.resolve(
            context = PendingChoiceContext.Proposal(
                commandId = CommandId("p-1"),
                kind = ProposalKind.SWORN,
                npcId = caoRenId,
                npcName = "Cao Ren",
                effectivePoints = 1200,
                totalCompat = 25,
            ),
            accepted = true,
            playerHeroId = playerId,
            relationships = emptyMap(),
            gameDay = 300,
            monthIndex = 10,
            kinshipGraph = graph,
        )
        assertTrue(decision.commands.isEmpty())
        assertTrue(decision.updatedRelationships.isEmpty())
    }
}
