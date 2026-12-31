package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.model.SiblingRole
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationScope
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceEdgeEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProposalEligibilityTest {
    private val campaign = "camp-68"
    private val allActions = ProposalKind.entries

    private fun hero(
        id: String,
        gender: HeroGender = HeroGender.MALE,
        specialRelations: Map<HeroId, SpecialRelationType>? = null,
    ) = HeroSnapshot(
        heroId = HeroId(id),
        name = id,
        gender = gender,
        age = 25,
        nativeSocial = specialRelations?.let { NativeSocialSnapshot(specialRelations = it) },
    )

    private fun edge(
        owner: String,
        target: String,
        role: FamilyEdgeRole,
        slot: FamilyEvidenceSlot = when (role) {
            FamilyEdgeRole.FATHER -> FamilyEvidenceSlot.FATHERS
            FamilyEdgeRole.MOTHER -> FamilyEvidenceSlot.MOTHERS
            FamilyEdgeRole.CHILD -> FamilyEvidenceSlot.CHILDREN
            FamilyEdgeRole.BROTHER, FamilyEdgeRole.SISTER, FamilyEdgeRole.SIBLING -> FamilyEvidenceSlot.SIBLINGS
            FamilyEdgeRole.UNKNOWN -> FamilyEvidenceSlot.UNKNOWN_ROLE_CODES
        },
        source: FamilyEvidenceSource = FamilyEvidenceSource.SCENARIO,
        day: Int = 10,
    ) = FamilyEvidenceEdgeEntity(
        campaignKey = campaign,
        ownerId = owner,
        targetId = target,
        source = source,
        slot = slot,
        role = role,
        observedDay = day,
    )

    private fun assertAllActions(
        a: HeroSnapshot,
        b: HeroSnapshot,
        prepared: PreparedFamilyEvidence,
        expected: ProposalFamilyDecision,
        specialRole: SpecialRelationType? = null,
    ) {
        for (action in allActions) {
            val forward = ProposalEligibility.check(a, b, action, specialRole, prepared)
            val reverse = ProposalEligibility.check(b, a, action, specialRole, prepared)
            assertEquals(expected, forward.decision, "Forward ${a.heroId.value}->${b.heroId.value} $action: ${forward.reason}")
            assertEquals(expected, reverse.decision, "Reverse ${b.heroId.value}->${a.heroId.value} $action: ${reverse.reason}")
            assertEquals(forward.decision, reverse.decision, "Input order must not alter verdict")
        }
    }

    @Test
    fun blocksAllKinshipKindsInBothDirectionsIncludingDeceasedHalfAndUnresolvedSiblings() {
        val cases = listOf(
            "parent-child" to listOf(edge("c", "p", FamilyEdgeRole.FATHER)),
            "grandparent-grandchild-deceased-intermediary" to listOf(
                edge("gc", "mid_dead", FamilyEdgeRole.FATHER),
                edge("mid_dead", "gp", FamilyEdgeRole.FATHER),
            ),
            "half-siblings" to listOf(
                edge("a", "shared_dad", FamilyEdgeRole.FATHER),
                edge("a", "mom_1", FamilyEdgeRole.MOTHER),
                edge("b", "shared_dad", FamilyEdgeRole.FATHER),
                edge("b", "mom_2", FamilyEdgeRole.MOTHER),
            ),
            "unknown-sibling-subtype" to listOf(edge("a", "b", FamilyEdgeRole.SIBLING)),
            "aunt-uncle-niece-nephew" to listOf(
                edge("n", "parent", FamilyEdgeRole.FATHER),
                edge("parent", "uncle", FamilyEdgeRole.BROTHER),
            ),
            "first-cousin-maternal-sun-style" to listOf(
                edge("c1", "m1", FamilyEdgeRole.MOTHER),
                edge("c2", "m2", FamilyEdgeRole.MOTHER),
                edge("m1", "mgp_dad", FamilyEdgeRole.FATHER),
                edge("m1", "mgp_mom", FamilyEdgeRole.MOTHER),
                edge("m2", "mgp_dad", FamilyEdgeRole.FATHER),
                edge("m2", "mgp_mom", FamilyEdgeRole.MOTHER),
            ),
        )
        val pairs = listOf(
            "c" to "p",
            "gc" to "gp",
            "a" to "b",
            "a" to "b",
            "n" to "uncle",
            "c1" to "c2",
        )
        cases.zip(pairs).forEach { (case, pair) ->
            val (label, edges) = case
            val prepared = PreparedFamilyEvidence.prepare(campaign, 50, edges)
            assertAllActions(hero(pair.first), hero(pair.second), prepared, ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP)
            assertTrue(
                ProposalEligibility.isBlockedOrDeferred(hero(pair.first), hero(pair.second), null, prepared),
                "Expected blocked for $label",
            )
        }
    }

    @Test
    fun caoCuratedCatalogueBlocksAllSixNewPairsInBothDirections() {
        val anchors = listOf(
            edge(CuratedGenealogyCatalogue.CAO_CAO_ID, CuratedGenealogyCatalogue.CAO_SONG_ID, FamilyEdgeRole.FATHER),
            edge(CuratedGenealogyCatalogue.CAO_DE_ID, CuratedGenealogyCatalogue.CAO_SONG_ID, FamilyEdgeRole.FATHER),
            edge(CuratedGenealogyCatalogue.CAO_CAO_ID, CuratedGenealogyCatalogue.CAO_DE_ID, FamilyEdgeRole.BROTHER),
            edge(CuratedGenealogyCatalogue.CAO_REN_ID, CuratedGenealogyCatalogue.CAO_CHUN_ID, FamilyEdgeRole.BROTHER),
        )
        val caoProfile = NativeScenarioProfileSnapshot(
            profileId = VanillaCampaignVerifier.VANILLA_PROFILE_ID,
            heroCatalogueSha256 = VanillaCampaignVerifier.EXPECTED_HERO_SHA256,
            storyHeroCatalogueSha256 = VanillaCampaignVerifier.EXPECTED_STORY_HERO_SHA256,
            gentryCatalogueSha256 = VanillaCampaignVerifier.EXPECTED_GENTRY_SHA256,
            anchorFamilies = mapOf(
                HeroId(CuratedGenealogyCatalogue.CAO_CAO_ID) to NativeFamilySnapshot(
                    fathers = setOf(HeroId(CuratedGenealogyCatalogue.CAO_SONG_ID)),
                    mothers = emptySet(),
                    children = emptySet(),
                    siblings = mapOf(HeroId(CuratedGenealogyCatalogue.CAO_DE_ID) to SiblingRole.SIBLING),
                ),
                HeroId(CuratedGenealogyCatalogue.CAO_DE_ID) to NativeFamilySnapshot(
                    fathers = setOf(HeroId(CuratedGenealogyCatalogue.CAO_SONG_ID)),
                    mothers = emptySet(),
                    children = emptySet(),
                    siblings = mapOf(HeroId(CuratedGenealogyCatalogue.CAO_CAO_ID) to SiblingRole.SIBLING),
                ),
                HeroId(CuratedGenealogyCatalogue.CAO_SONG_ID) to NativeFamilySnapshot(
                    fathers = emptySet(),
                    mothers = emptySet(),
                    children = setOf(HeroId(CuratedGenealogyCatalogue.CAO_CAO_ID), HeroId(CuratedGenealogyCatalogue.CAO_DE_ID)),
                    siblings = emptyMap(),
                ),
                HeroId(CuratedGenealogyCatalogue.CAO_REN_ID) to NativeFamilySnapshot(
                    fathers = emptySet(),
                    mothers = emptySet(),
                    children = emptySet(),
                    siblings = mapOf(HeroId(CuratedGenealogyCatalogue.CAO_CHUN_ID) to SiblingRole.SIBLING),
                ),
                HeroId(CuratedGenealogyCatalogue.CAO_CHUN_ID) to NativeFamilySnapshot(
                    fathers = emptySet(),
                    mothers = emptySet(),
                    children = emptySet(),
                    siblings = mapOf(HeroId(CuratedGenealogyCatalogue.CAO_REN_ID) to SiblingRole.SIBLING),
                ),
            ),
        )
        val prepared = PreparedFamilyEvidence.prepare(campaign, 50, anchors, scenarioId = "S10102", scenarioProfile = caoProfile)
        assertEquals(true, prepared.verification?.verified)

        val newPairs = listOf(
            CuratedGenealogyCatalogue.CAO_CAO_ID to CuratedGenealogyCatalogue.CAO_REN_ID,
            CuratedGenealogyCatalogue.CAO_CAO_ID to CuratedGenealogyCatalogue.CAO_CHUN_ID,
            CuratedGenealogyCatalogue.CAO_DE_ID to CuratedGenealogyCatalogue.CAO_REN_ID,
            CuratedGenealogyCatalogue.CAO_DE_ID to CuratedGenealogyCatalogue.CAO_CHUN_ID,
            CuratedGenealogyCatalogue.CAO_SONG_ID to CuratedGenealogyCatalogue.CAO_REN_ID,
            CuratedGenealogyCatalogue.CAO_SONG_ID to CuratedGenealogyCatalogue.CAO_CHUN_ID,
        )
        for ((a, b) in newPairs) {
            assertAllActions(hero(a), hero(b), prepared, ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP)
            val check = ProposalEligibility.check(hero(a), hero(b), ProposalKind.CONFESS, null, prepared)
            assertTrue(FamilyEvidenceSource.CURATED_HISTORICAL in check.sources)
            assertFalse(check.reason.contains("placeholder:"), "Placeholder must not leak into check reason")
        }

        // Unrelated hero in the same clan GI100715 stays allowed.
        val orgEdges = listOf(
            OrganizationEvidenceEdgeEntity(
                campaignKey = campaign,
                organizationScope = OrganizationScope.CLAN,
                organizationId = CuratedGenealogyCatalogue.CAO_GENTRY_ID,
                source = OrganizationEvidenceSource.SCENARIO,
                slot = OrganizationEvidenceSlot.CLAN_MEMBERS,
                heroId = "unrelated_a",
                role = OrganizationEdgeRole.CLAN_MEMBER,
                observedDay = 10,
            ),
            OrganizationEvidenceEdgeEntity(
                campaignKey = campaign,
                organizationScope = OrganizationScope.CLAN,
                organizationId = CuratedGenealogyCatalogue.CAO_GENTRY_ID,
                source = OrganizationEvidenceSource.SCENARIO,
                slot = OrganizationEvidenceSlot.CLAN_MEMBERS,
                heroId = "unrelated_b",
                role = OrganizationEdgeRole.CLAN_MEMBER,
                observedDay = 10,
            ),
        )
        val unrelatedPrepared = PreparedFamilyEvidence.prepare(campaign, 50, anchors, scenarioId = "S10102", organizationEdges = orgEdges, scenarioProfile = caoProfile)
        assertAllActions(hero("unrelated_a"), hero("unrelated_b"), unrelatedPrepared, ProposalFamilyDecision.ALLOWED)
    }

    @Test
    fun disputedSharedGrandfatherDefersWhileUnrelatedAbsentAndSharedClanAllow() {
        // Two competing fathers for pA (gp_shared vs gp_other) -> cousins with B depend on disputed gp_shared.
        val disputedGrandparent = listOf(
            edge("a", "pA", FamilyEdgeRole.FATHER),
            edge("b", "pB", FamilyEdgeRole.FATHER),
            edge("pB", "gp_shared", FamilyEdgeRole.FATHER),
            edge("pA", "gp_shared", FamilyEdgeRole.FATHER, source = FamilyEvidenceSource.LIVE, day = 20),
            edge("pA", "gp_other", FamilyEdgeRole.FATHER, source = FamilyEvidenceSource.LIVE, day = 21),
        )
        val preparedDisputed = PreparedFamilyEvidence.prepare(campaign, 50, disputedGrandparent)
        assertAllActions(hero("a"), hero("b"), preparedDisputed, ProposalFamilyDecision.DEFERRED_RELEVANT_DISPUTE)

        // Reverse edge order yields identical result.
        val reversedPrepared = PreparedFamilyEvidence.prepare(campaign, 50, disputedGrandparent.reversed())
        assertAllActions(hero("a"), hero("b"), reversedPrepared, ProposalFamilyDecision.DEFERRED_RELEVANT_DISPUTE)

        // Absent parents allow.
        val emptyPrepared = PreparedFamilyEvidence.prepare(campaign, 50, emptyList())
        assertAllActions(hero("x"), hero("y"), emptyPrepared, ProposalFamilyDecision.ALLOWED)

        // Unrelated dispute on another branch allows.
        val unrelatedDispute = listOf(
            edge("u1", "u_f1", FamilyEdgeRole.FATHER),
            edge("u1", "u_f2", FamilyEdgeRole.FATHER),
        )
        val unrelatedPrepared = PreparedFamilyEvidence.prepare(campaign, 50, unrelatedDispute)
        assertAllActions(hero("x"), hero("y"), unrelatedPrepared, ProposalFamilyDecision.ALLOWED)

        // Self-loop alone never defers.
        val selfLoop = listOf(edge("x", "x", FamilyEdgeRole.FATHER))
        val selfLoopPrepared = PreparedFamilyEvidence.prepare(campaign, 50, selfLoop)
        assertAllActions(hero("x"), hero("y"), selfLoopPrepared, ProposalFamilyDecision.ALLOWED)

        // Dispute > 2 hops away on an ancestor's father cannot relate A and B.
        val deepDispute = listOf(
            edge("a", "pA", FamilyEdgeRole.FATHER),
            edge("pA", "gpA", FamilyEdgeRole.FATHER),
            edge("gpA", "ggp_1", FamilyEdgeRole.FATHER),
            edge("gpA", "ggp_2", FamilyEdgeRole.FATHER),
            edge("b", "pB", FamilyEdgeRole.FATHER),
            edge("pB", "gpB", FamilyEdgeRole.FATHER),
            edge("gpB", "ggp_1", FamilyEdgeRole.FATHER),
        )
        val deepPrepared = PreparedFamilyEvidence.prepare(campaign, 50, deepDispute)
        assertAllActions(hero("a"), hero("b"), deepPrepared, ProposalFamilyDecision.ALLOWED)
    }

    @Test
    fun confirmedPathWinsOverSeparateDisputeAndMutuallyExclusiveClaimsCannotCombine() {
        // Confirmed explicit sibling overrides separate conflicting father dispute.
        val edges = listOf(
            edge("a", "b", FamilyEdgeRole.BROTHER),
            edge("a", "f1", FamilyEdgeRole.FATHER),
            edge("a", "f2", FamilyEdgeRole.FATHER),
        )
        val prepared = PreparedFamilyEvidence.prepare(campaign, 50, edges)
        assertAllActions(hero("a"), hero("b"), prepared, ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP)

        // Direct native blood role blocks even with no family_evidence_edges.
        val emptyPrepared = PreparedFamilyEvidence.prepare(campaign, 50, emptyList())
        val a = hero("a", specialRelations = mapOf(HeroId("b") to SpecialRelationType.FATHER))
        val b = hero("b")
        assertAllActions(a, b, emptyPrepared, ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP)

        // Disjoint complete parents disprove explicit sibling claim -> ALLOWED.
        val disprovedSibling = listOf(
            edge("a", "fA", FamilyEdgeRole.FATHER),
            edge("a", "mA", FamilyEdgeRole.MOTHER),
            edge("b", "fB", FamilyEdgeRole.FATHER),
            edge("b", "mB", FamilyEdgeRole.MOTHER),
            edge("a", "b", FamilyEdgeRole.BROTHER),
        )
        val disprovedPrepared = PreparedFamilyEvidence.prepare(campaign, 50, disprovedSibling)
        assertAllActions(hero("a"), hero("b"), disprovedPrepared, ProposalFamilyDecision.ALLOWED)

        // Contradicting LIVE father on Cao Song defers Cao Cao <-> Cao Ren while preserving native observation.
        val anchors = listOf(
            edge(CuratedGenealogyCatalogue.CAO_CAO_ID, CuratedGenealogyCatalogue.CAO_SONG_ID, FamilyEdgeRole.FATHER),
            edge(CuratedGenealogyCatalogue.CAO_DE_ID, CuratedGenealogyCatalogue.CAO_SONG_ID, FamilyEdgeRole.FATHER),
            edge(CuratedGenealogyCatalogue.CAO_CAO_ID, CuratedGenealogyCatalogue.CAO_DE_ID, FamilyEdgeRole.BROTHER),
            edge(CuratedGenealogyCatalogue.CAO_REN_ID, CuratedGenealogyCatalogue.CAO_CHUN_ID, FamilyEdgeRole.BROTHER),
            edge(CuratedGenealogyCatalogue.CAO_SONG_ID, "WJ_ALT_FATHER", FamilyEdgeRole.FATHER, source = FamilyEvidenceSource.LIVE, day = 30),
        )
        val liveConflictProfile = NativeScenarioProfileSnapshot(
            profileId = VanillaCampaignVerifier.VANILLA_PROFILE_ID,
            heroCatalogueSha256 = VanillaCampaignVerifier.EXPECTED_HERO_SHA256,
            storyHeroCatalogueSha256 = VanillaCampaignVerifier.EXPECTED_STORY_HERO_SHA256,
            gentryCatalogueSha256 = VanillaCampaignVerifier.EXPECTED_GENTRY_SHA256,
            anchorFamilies = mapOf(
                HeroId(CuratedGenealogyCatalogue.CAO_CAO_ID) to NativeFamilySnapshot(
                    fathers = setOf(HeroId(CuratedGenealogyCatalogue.CAO_SONG_ID)),
                    mothers = emptySet(),
                    children = emptySet(),
                    siblings = mapOf(HeroId(CuratedGenealogyCatalogue.CAO_DE_ID) to SiblingRole.SIBLING),
                ),
                HeroId(CuratedGenealogyCatalogue.CAO_DE_ID) to NativeFamilySnapshot(
                    fathers = setOf(HeroId(CuratedGenealogyCatalogue.CAO_SONG_ID)),
                    mothers = emptySet(),
                    children = emptySet(),
                    siblings = mapOf(HeroId(CuratedGenealogyCatalogue.CAO_CAO_ID) to SiblingRole.SIBLING),
                ),
                HeroId(CuratedGenealogyCatalogue.CAO_SONG_ID) to NativeFamilySnapshot(
                    fathers = emptySet(),
                    mothers = emptySet(),
                    children = setOf(HeroId(CuratedGenealogyCatalogue.CAO_CAO_ID), HeroId(CuratedGenealogyCatalogue.CAO_DE_ID)),
                    siblings = emptyMap(),
                ),
                HeroId(CuratedGenealogyCatalogue.CAO_REN_ID) to NativeFamilySnapshot(
                    fathers = emptySet(),
                    mothers = emptySet(),
                    children = emptySet(),
                    siblings = mapOf(HeroId(CuratedGenealogyCatalogue.CAO_CHUN_ID) to SiblingRole.SIBLING),
                ),
                HeroId(CuratedGenealogyCatalogue.CAO_CHUN_ID) to NativeFamilySnapshot(
                    fathers = emptySet(),
                    mothers = emptySet(),
                    children = emptySet(),
                    siblings = mapOf(HeroId(CuratedGenealogyCatalogue.CAO_REN_ID) to SiblingRole.SIBLING),
                ),
            ),
        )
        val liveConflict = PreparedFamilyEvidence.prepare(campaign, 50, anchors, scenarioId = "S10102", scenarioProfile = liveConflictProfile)
        assertAllActions(
            hero(CuratedGenealogyCatalogue.CAO_CAO_ID),
            hero(CuratedGenealogyCatalogue.CAO_REN_ID),
            liveConflict,
            ProposalFamilyDecision.DEFERRED_RELEVANT_DISPUTE,
        )
    }

    @Test
    fun reusesSinglePreparedFamilyGraphAndCachesPerUnorderedPairAcrossActions() {
        val anchors = listOf(
            edge("a", "p1", FamilyEdgeRole.FATHER),
            edge("b", "p2", FamilyEdgeRole.FATHER),
            edge("p1", "gp", FamilyEdgeRole.FATHER),
            edge("p2", "gp", FamilyEdgeRole.FATHER),
            edge("x", "y", FamilyEdgeRole.BROTHER),
        )
        val prepared = PreparedFamilyEvidence.prepare(campaign, 50, anchors)
        assertEquals(1, prepared.graphPreparationCount)

        for (action in allActions) {
            ProposalEligibility.check(hero("a"), hero("b"), action, null, prepared)
            ProposalEligibility.check(hero("b"), hero("a"), action, null, prepared)
            ProposalEligibility.check(hero("x"), hero("y"), action, null, prepared)
        }
        assertEquals(1, prepared.graphPreparationCount)
        assertEquals(2, prepared.resolvedPairCount)

        // Matches direct FamilyKinshipResolver.resolve in both directions.
        val directAB = io.github.hvtklab.heroai.server.domain.social.FamilyKinshipResolver.resolve(campaign, "a", "b", 50, anchors)
        val preparedAB = prepared.explain("a", "b")
        assertEquals(directAB.supportedPaths, preparedAB.supportedPaths)
        assertEquals(directAB.quarantinedClaims, preparedAB.quarantinedClaims)
    }
}
