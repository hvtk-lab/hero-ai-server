package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.command.PromptPlayerChoiceCommand
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.hero.HeroStats
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationScope
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceEdgeEntity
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
            Relationship(
                pair = it,
                metrics = RelationMetrics(favor = 1250),
                compatibility = DynamicCompatibility(battle = 9, social = 3),
            )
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
                    metrics = RelationMetrics(favor = 1200),
                    compatibility = DynamicCompatibility(battle = 9, social = 4),
                ),
            ),
            playerHeroId = null,
        )

        assertTrue(result.commands.isEmpty())
        val updated = result.updatedRelationships.single()
        assertEquals(null, updated.specialRole)
        assertEquals(date.inWholeMonths + MonthlyMajorEventsProcessor.REJECTION_COOLDOWN_MONTHS, updated.cooldownUntilMonthIndex)
    }

    @Test
    fun confirmedCousinAndDisputedGrandparentBlockAllMilestonesWhileSharedClanRemainsEligible() {
        val alwaysPassRandom = object : Random() {
            override fun nextBits(bitCount: Int): Int = 0
            override fun nextInt(until: Int): Int = 0
        }
        val processor = MonthlyMajorEventsProcessor(
            random = alwaysPassRandom,
            nextCommandId = { CommandId("cmd-68") },
        )
        val faction = FactionId("wei")
        val date = GameDate(196, 6, 1)
        val cousinM = HeroSnapshot(
            heroId = HeroId("hero_c1"), name = "Cousin M", factionId = faction,
            gender = HeroGender.MALE, age = 25, stats = HeroStats(charm = 90), traits = listOf("LikeWine"),
        )
        val cousinF = HeroSnapshot(
            heroId = HeroId("hero_c2"), name = "Cousin F", factionId = faction,
            gender = HeroGender.FEMALE, age = 23, stats = HeroStats(charm = 90), traits = listOf("LikeWine"),
        )
        val cousinPair = HeroPair.of(cousinM.heroId, cousinF.heroId)
        val baseRel = Relationship(
            pair = cousinPair,
            metrics = RelationMetrics(favor = 1300),
            compatibility = DynamicCompatibility(battle = 9, social = 9),
        )
        fun familyEdge(owner: String, target: String, role: FamilyEdgeRole, slot: FamilyEvidenceSlot, day: Int = 1) =
            FamilyEvidenceEdgeEntity(
                campaignKey = "camp-m",
                ownerId = owner,
                targetId = target,
                source = FamilyEvidenceSource.SCENARIO,
                slot = slot,
                role = role,
                observedDay = day,
            )

        // Confirmed first cousins via shared grandparent (no direct role on pair) -> no bond, prompt, notice, or journal.
        val cousinEvidence = PreparedFamilyEvidence.prepare(
            campaignKey = "camp-m",
            cutoffDay = date.gameDay,
            edges = listOf(
                familyEdge("hero_c1", "p1", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
                familyEdge("hero_c2", "p2", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
                familyEdge("p1", "gp", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
                familyEdge("p2", "gp", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
            ),
        )
        for (stageRole in listOf(null, SpecialRelationType.BELOVED)) {
            val res = processor.process(
                event = DayTickEvent(date, listOf(cousinM, cousinF)),
                existingRelationships = mapOf(cousinPair to baseRel.copy(specialRole = stageRole)),
                playerHeroId = null,
                familyEvidence = cousinEvidence,
            )
            assertTrue(res.commands.isEmpty(), "Expected no commands for cousin with role=$stageRole")
            assertTrue(res.pendingChoices.isEmpty())
            assertTrue(res.memories.isEmpty())
            assertTrue(res.updatedRelationships.isEmpty())
        }

        // Disputed shared grandparent defers without bond, cooldown, or points change.
        val disputedEvidence = PreparedFamilyEvidence.prepare(
            campaignKey = "camp-m",
            cutoffDay = date.gameDay,
            edges = listOf(
                familyEdge("hero_c1", "p1", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
                familyEdge("hero_c2", "p2", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
                familyEdge("p2", "gp_shared", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
                familyEdge("p1", "gp_shared", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS, day = 2),
                familyEdge("p1", "gp_other", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS, day = 3),
            ),
        )
        val disputedRes = processor.process(
            event = DayTickEvent(date, listOf(cousinM, cousinF)),
            existingRelationships = mapOf(cousinPair to baseRel),
            playerHeroId = null,
            familyEvidence = disputedEvidence,
        )
        assertTrue(disputedRes.commands.isEmpty())
        assertTrue(disputedRes.pendingChoices.isEmpty())
        assertTrue(disputedRes.memories.isEmpty())
        assertTrue(disputedRes.updatedRelationships.isEmpty())

        // Shared clan alone (#67) with no family path or conflict proceeds normally.
        val sharedClanOnly = PreparedFamilyEvidence.prepare(
            campaignKey = "camp-m",
            cutoffDay = date.gameDay,
            edges = emptyList(),
            organizationEdges = listOf(
                OrganizationEvidenceEdgeEntity(
                    campaignKey = "camp-m",
                    organizationScope = OrganizationScope.CLAN,
                    organizationId = "GI100715",
                    source = OrganizationEvidenceSource.SCENARIO,
                    slot = OrganizationEvidenceSlot.CLAN_MEMBERS,
                    heroId = "hero_c1",
                    role = OrganizationEdgeRole.CLAN_MEMBER,
                    observedDay = 1,
                ),
                OrganizationEvidenceEdgeEntity(
                    campaignKey = "camp-m",
                    organizationScope = OrganizationScope.CLAN,
                    organizationId = "GI100715",
                    source = OrganizationEvidenceSource.SCENARIO,
                    slot = OrganizationEvidenceSlot.CLAN_MEMBERS,
                    heroId = "hero_c2",
                    role = OrganizationEdgeRole.CLAN_MEMBER,
                    observedDay = 1,
                ),
            ),
        )
        val clanRes = processor.process(
            event = DayTickEvent(date, listOf(cousinM, cousinF)),
            existingRelationships = mapOf(cousinPair to baseRel),
            playerHeroId = null,
            familyEvidence = sharedClanOnly,
        )
        assertTrue(clanRes.commands.isNotEmpty(), "Shared clan alone must not block eligible milestone")
        assertTrue(clanRes.updatedRelationships.isNotEmpty())
    }
}
