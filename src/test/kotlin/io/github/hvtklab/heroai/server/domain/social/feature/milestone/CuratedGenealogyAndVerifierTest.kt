package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.model.SiblingRole
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
import io.github.hvtklab.heroai.server.domain.social.FamilyKinshipResolver
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipKind
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationScope
import io.github.hvtklab.heroai.server.domain.social.model.ParentalRole
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.SiblingCertainty
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceEdgeEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.campaign
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.edge
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.vanillaCaoAnchorEdges
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.vanillaCaoClanEdges
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.verifiedCaoProfile
import kotlin.test.assertTrue

internal object CaoTestData {
    const val campaign = "camp-cao"

    fun edge(
        owner: String,
        target: String,
        role: FamilyEdgeRole,
        slot: FamilyEvidenceSlot,
        source: FamilyEvidenceSource = FamilyEvidenceSource.SCENARIO,
        day: Int = 1,
        campaignKey: String = campaign,
    ) = FamilyEvidenceEdgeEntity(
        campaignKey = campaignKey,
        ownerId = owner,
        targetId = target,
        source = source,
        slot = slot,
        role = role,
        observedDay = day,
    )

    fun vanillaCaoAnchorEdges(campaignKey: String = campaign): List<FamilyEvidenceEdgeEntity> = listOf(
        edge(CuratedGenealogyCatalogue.CAO_CAO_ID, CuratedGenealogyCatalogue.CAO_SONG_ID, FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS, campaignKey = campaignKey),
        edge(CuratedGenealogyCatalogue.CAO_DE_ID, CuratedGenealogyCatalogue.CAO_SONG_ID, FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS, campaignKey = campaignKey),
        edge(CuratedGenealogyCatalogue.CAO_SONG_ID, CuratedGenealogyCatalogue.CAO_CAO_ID, FamilyEdgeRole.CHILD, FamilyEvidenceSlot.CHILDREN, campaignKey = campaignKey),
        edge(CuratedGenealogyCatalogue.CAO_SONG_ID, CuratedGenealogyCatalogue.CAO_DE_ID, FamilyEdgeRole.CHILD, FamilyEvidenceSlot.CHILDREN, campaignKey = campaignKey),
        edge(CuratedGenealogyCatalogue.CAO_CAO_ID, CuratedGenealogyCatalogue.CAO_DE_ID, FamilyEdgeRole.BROTHER, FamilyEvidenceSlot.SIBLINGS, campaignKey = campaignKey),
        edge(CuratedGenealogyCatalogue.CAO_DE_ID, CuratedGenealogyCatalogue.CAO_CAO_ID, FamilyEdgeRole.BROTHER, FamilyEvidenceSlot.SIBLINGS, campaignKey = campaignKey),
        edge(CuratedGenealogyCatalogue.CAO_REN_ID, CuratedGenealogyCatalogue.CAO_CHUN_ID, FamilyEdgeRole.BROTHER, FamilyEvidenceSlot.SIBLINGS, campaignKey = campaignKey),
        edge(CuratedGenealogyCatalogue.CAO_CHUN_ID, CuratedGenealogyCatalogue.CAO_REN_ID, FamilyEdgeRole.BROTHER, FamilyEvidenceSlot.SIBLINGS, campaignKey = campaignKey),
    )

    fun vanillaCaoClanEdges(campaignKey: String = campaign): List<OrganizationEvidenceEdgeEntity> =
        CuratedGenealogyCatalogue.CAO_ANCHOR_HERO_IDS.map { heroId ->
            OrganizationEvidenceEdgeEntity(
                campaignKey = campaignKey,
                organizationScope = OrganizationScope.CLAN,
                organizationId = CuratedGenealogyCatalogue.CAO_GENTRY_ID,
                source = OrganizationEvidenceSource.SCENARIO,
                slot = OrganizationEvidenceSlot.CLAN_MEMBERS,
                heroId = heroId,
                role = OrganizationEdgeRole.CLAN_MEMBER,
                observedDay = 1,
            )
        }

    fun verifiedCaoProfile(
        profileId: String? = VanillaCampaignVerifier.VANILLA_PROFILE_ID,
        heroSha: String? = VanillaCampaignVerifier.EXPECTED_HERO_SHA256,
        storySha: String? = VanillaCampaignVerifier.EXPECTED_STORY_HERO_SHA256,
        gentrySha: String? = VanillaCampaignVerifier.EXPECTED_GENTRY_SHA256,
        overrideAnchors: Map<HeroId, NativeFamilySnapshot>? = null,
    ) = NativeScenarioProfileSnapshot(
        profileId = profileId,
        heroCatalogueSha256 = heroSha,
        storyHeroCatalogueSha256 = storySha,
        gentryCatalogueSha256 = gentrySha,
        anchorFamilies = overrideAnchors ?: mapOf(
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
}

class CuratedGenealogyAndVerifierTest {
    @Test
    fun all23VanillaScenariosVerifyAndProduceExactSixNewCaoPairs() {
        assertEquals(23, VanillaCampaignVerifier.VERIFIED_VANILLA_SCENARIO_IDS.size)
        val anchors = vanillaCaoAnchorEdges()
        val clanEdges = vanillaCaoClanEdges()
        val clanCov = listOf(
            OrganizationEvidenceCoverageEntity(
                campaignKey = campaign,
                organizationScope = OrganizationScope.CLAN,
                organizationId = CuratedGenealogyCatalogue.CAO_GENTRY_ID,
                source = OrganizationEvidenceSource.SCENARIO,
                slot = OrganizationEvidenceSlot.CLAN_MEMBERS,
                status = OrganizationCoverageStatus.PRESENT,
                observedDay = 1,
            ),
        )
        val profile = verifiedCaoProfile()
        for (scenarioId in VanillaCampaignVerifier.VERIFIED_VANILLA_SCENARIO_IDS) {
            val result = VanillaCampaignVerifier.verify(campaign, scenarioId, 1, anchors, clanEdges, clanCov, scenarioProfile = profile)
            assertTrue(result.verified, "Expected $scenarioId to verify, got ${result.reason}")
            assertEquals(CuratedGenealogyCatalogue.CAO_V1_VERSION, result.catalogueVersion)
        }
        // F1: deceased Cao De and Cao Song absent from DB edges still verify via runtime scenarioProfile.
        val showOnly = anchors.filter {
            it.ownerId != CuratedGenealogyCatalogue.CAO_DE_ID && it.ownerId != CuratedGenealogyCatalogue.CAO_SONG_ID
        }
        assertTrue(VanillaCampaignVerifier.verify(campaign, "S10102", 1, showOnly, scenarioProfile = profile).verified)

        val curatedEdges = anchors + CuratedGenealogyCatalogue.CAO_V1.toReadOnlyEdges(campaign)
        assertTrue(CuratedGenealogyCatalogue.CAO_V1.toReadOnlyEdges(campaign).all {
            it.source == FamilyEvidenceSource.CURATED_HISTORICAL
        })

        // Compare full real-hero pair matrix before vs after cao-v1.
        val realHeroes = CuratedGenealogyCatalogue.CAO_ANCHOR_HERO_IDS.sorted()
        val beforeKinds = linkedMapOf<Pair<String, String>, Set<FamilyKinshipKind>>()
        val afterKinds = linkedMapOf<Pair<String, String>, Set<FamilyKinshipKind>>()
        for (i in realHeroes.indices) {
            for (j in i + 1 until realHeroes.size) {
                val a = realHeroes[i]
                val b = realHeroes[j]
                val before = FamilyKinshipResolver.resolve(campaign, a, b, 1, anchors)
                val after = FamilyKinshipResolver.resolve(campaign, a, b, 1, curatedEdges)
                beforeKinds[a to b] = before.supportedPaths.mapTo(linkedSetOf()) { it.kind }
                afterKinds[a to b] = after.supportedPaths.mapTo(linkedSetOf()) { it.kind }
            }
        }

        val newlyConnected = afterKinds.keys.filter { beforeKinds[it].orEmpty().isEmpty() && afterKinds[it].orEmpty().isNotEmpty() }.toSet()
        val expectedNew = setOf(
            setOf(CuratedGenealogyCatalogue.CAO_CAO_ID, CuratedGenealogyCatalogue.CAO_REN_ID),
            setOf(CuratedGenealogyCatalogue.CAO_CAO_ID, CuratedGenealogyCatalogue.CAO_CHUN_ID),
            setOf(CuratedGenealogyCatalogue.CAO_DE_ID, CuratedGenealogyCatalogue.CAO_REN_ID),
            setOf(CuratedGenealogyCatalogue.CAO_DE_ID, CuratedGenealogyCatalogue.CAO_CHUN_ID),
            setOf(CuratedGenealogyCatalogue.CAO_SONG_ID, CuratedGenealogyCatalogue.CAO_REN_ID),
            setOf(CuratedGenealogyCatalogue.CAO_SONG_ID, CuratedGenealogyCatalogue.CAO_CHUN_ID),
        )
        assertEquals(expectedNew, newlyConnected.map { setOf(it.first, it.second) }.toSet())

        // Verify exact kinds: 4 FIRST_COUSIN and 2 uncle-nephew pairs.
        for ((a, b) in listOf(
            CuratedGenealogyCatalogue.CAO_CAO_ID to CuratedGenealogyCatalogue.CAO_REN_ID,
            CuratedGenealogyCatalogue.CAO_CAO_ID to CuratedGenealogyCatalogue.CAO_CHUN_ID,
            CuratedGenealogyCatalogue.CAO_DE_ID to CuratedGenealogyCatalogue.CAO_REN_ID,
            CuratedGenealogyCatalogue.CAO_DE_ID to CuratedGenealogyCatalogue.CAO_CHUN_ID,
        )) {
            val exp = FamilyKinshipResolver.resolve(campaign, a, b, 1, curatedEdges)
            assertEquals(setOf(FamilyKinshipKind.FIRST_COUSIN), exp.supportedPaths.map { it.kind }.toSet())
            assertTrue(
                exp.supportedPaths.flatMap { it.steps }.flatMap { it.evidence }
                    .any { it.source == FamilyEvidenceSource.CURATED_HISTORICAL },
            )
        }
        for (nephew in listOf(CuratedGenealogyCatalogue.CAO_REN_ID, CuratedGenealogyCatalogue.CAO_CHUN_ID)) {
            val forward = FamilyKinshipResolver.resolve(campaign, CuratedGenealogyCatalogue.CAO_SONG_ID, nephew, 1, curatedEdges)
            val reverse = FamilyKinshipResolver.resolve(campaign, nephew, CuratedGenealogyCatalogue.CAO_SONG_ID, 1, curatedEdges)
            assertEquals(setOf(FamilyKinshipKind.SIBLING_CHILD), forward.supportedPaths.map { it.kind }.toSet())
            assertEquals(setOf(FamilyKinshipKind.PARENT_SIBLING), reverse.supportedPaths.map { it.kind }.toSet())
        }

        // Existing sibling pairs keep UNRESOLVED certainty.
        val caoSiblings = FamilyKinshipResolver.resolve(campaign, CuratedGenealogyCatalogue.CAO_CAO_ID, CuratedGenealogyCatalogue.CAO_DE_ID, 1, curatedEdges)
        assertTrue(caoSiblings.supportedPaths.all { it.kind == FamilyKinshipKind.SIBLING && it.siblingCertainty == SiblingCertainty.UNRESOLVED })
        val renChunSiblings = FamilyKinshipResolver.resolve(campaign, CuratedGenealogyCatalogue.CAO_REN_ID, CuratedGenealogyCatalogue.CAO_CHUN_ID, 1, curatedEdges)
        assertTrue(renChunSiblings.supportedPaths.all { it.kind == FamilyKinshipKind.SIBLING && it.siblingCertainty == SiblingCertainty.UNRESOLVED })
    }

    @Test
    fun rejectsUnknownScenariosAndModifiedCopiesReusingVanillaIds() {
        val anchors = vanillaCaoAnchorEdges()
        val profile = verifiedCaoProfile()
        assertFalse(VanillaCampaignVerifier.verify(campaign, "S99999", 1, anchors, scenarioProfile = profile).verified)
        // Missing proof (legacy/older client) falls back to native-only.
        assertFalse(VanillaCampaignVerifier.verify(campaign, "S10102", 1, anchors, scenarioProfile = null).verified)
        // Wrong profile ID or modified installed catalogue hash falls back to native-only.
        assertFalse(VanillaCampaignVerifier.verify(campaign, "S10102", 1, anchors, scenarioProfile = verifiedCaoProfile(profileId = "mod-1")).verified)
        assertFalse(VanillaCampaignVerifier.verify(campaign, "S10102", 1, anchors, scenarioProfile = verifiedCaoProfile(heroSha = "bad")).verified)

        // Runtime override leaving installed files untouched (Cao De given alternate father).
        val runtimeOverride = profile.anchorFamilies!!.toMutableMap().apply {
            put(
                HeroId(CuratedGenealogyCatalogue.CAO_DE_ID),
                NativeFamilySnapshot(
                    fathers = setOf(HeroId("WJ99999")),
                    mothers = emptySet(),
                    children = emptySet(),
                    siblings = mapOf(HeroId(CuratedGenealogyCatalogue.CAO_CAO_ID) to SiblingRole.SIBLING),
                ),
            )
        }
        assertFalse(VanillaCampaignVerifier.verify(campaign, "S10102", 1, emptyList(), scenarioProfile = verifiedCaoProfile(overrideAnchors = runtimeOverride)).verified)

        // T04 (R2): Valid hashes + stored SCENARIO links + 5 EMPTY loaded runtime anchors MUST FAIL!
        val emptySnap = NativeFamilySnapshot(
            fathers = emptySet(),
            mothers = emptySet(),
            children = emptySet(),
            siblings = emptyMap(),
        )
        val fiveEmptyAnchors = CuratedGenealogyCatalogue.CAO_ANCHOR_HERO_IDS.associate { HeroId(it) to emptySnap }
        val emptyRuntimeResult = VanillaCampaignVerifier.verify(
            campaign, "S10102", 1, anchors,
            scenarioProfile = verifiedCaoProfile(overrideAnchors = fiveEmptyAnchors),
        )
        assertFalse(emptyRuntimeResult.verified, "Stored SCENARIO links must never mask empty runtime anchors (R2)")
        assertTrue(emptyRuntimeResult.reason.startsWith("missing_runtime_anchor_link:"))

        // One missing link (drop Cao De's father link) -> fails even with full stored anchors.
        val missingOneLink = profile.anchorFamilies!!.toMutableMap().apply {
            put(
                HeroId(CuratedGenealogyCatalogue.CAO_DE_ID),
                NativeFamilySnapshot(
                    fathers = emptySet(),
                    mothers = emptySet(),
                    children = emptySet(),
                    siblings = mapOf(HeroId(CuratedGenealogyCatalogue.CAO_CAO_ID) to SiblingRole.SIBLING),
                ),
            )
            put(
                HeroId(CuratedGenealogyCatalogue.CAO_SONG_ID),
                NativeFamilySnapshot(
                    fathers = emptySet(),
                    mothers = emptySet(),
                    children = setOf(HeroId(CuratedGenealogyCatalogue.CAO_CAO_ID)),
                    siblings = emptyMap(),
                ),
            )
        }
        assertFalse(
            VanillaCampaignVerifier.verify(
                campaign, "S10102", 1, anchors,
                scenarioProfile = verifiedCaoProfile(overrideAnchors = missingOneLink),
            ).verified,
        )

        val de = HeroId(CuratedGenealogyCatalogue.CAO_DE_ID)
        val song = HeroId(CuratedGenealogyCatalogue.CAO_SONG_ID)
        for (mother in listOf(emptySet(), setOf(song))) {
            val loaded = profile.anchorFamilies!!.toMutableMap()
            loaded[de] = loaded.getValue(de).copy(fathers = emptySet(), mothers = mother)
            for (stored in listOf(emptyList(), anchors)) {
                assertFalse(VanillaCampaignVerifier.verify(
                    campaign, "S10102", 1, stored, scenarioProfile = verifiedCaoProfile(overrideAnchors = loaded),
                ).verified, "A reverse child entry cannot prove a directed father slot")
            }
        }

        // Mod reusing S10102 and hero IDs but giving Cao Ren an alternate scenario father.
        val modified = anchors + edge(CuratedGenealogyCatalogue.CAO_REN_ID, "WJ99999", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS)
        val modResult = VanillaCampaignVerifier.verify(campaign, "S10102", 1, modified, scenarioProfile = profile)
        assertFalse(modResult.verified)
        assertNull(modResult.catalogue)

        // Mod removing Cao Ren from GI100715 clan membership.
        val alteredClan = vanillaCaoClanEdges().filterNot { it.heroId == CuratedGenealogyCatalogue.CAO_REN_ID }
        val clanResult = VanillaCampaignVerifier.verify(campaign, "S10102", 1, anchors, alteredClan, scenarioProfile = profile)
        assertFalse(clanResult.verified)

        // A verified session never enables a second campaign with missing/unverified proof.
        val otherCampaign = "camp-mod"
        assertTrue(VanillaCampaignVerifier.verify(campaign, "S10102", 1, anchors, scenarioProfile = profile).verified)
        assertFalse(VanillaCampaignVerifier.verify(otherCampaign, "S10102", 1, vanillaCaoAnchorEdges(otherCampaign), scenarioProfile = null).verified)
    }

    @Test
    fun catalogueValidationRejectsCollisionsCyclesConflictingParentsAndUnusedNodes() {
        // Collision with real hero ID.
        assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyCatalogue.CAO_V1.validate(knownRealHeroIds = setOf(CuratedGenealogyCatalogue.CAO_GRANDPARENT_ID))
        }
        // Cycle.
        assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyCatalogue(
                version = "bad-cycle",
                familyName = "Bad",
                clanId = "GI1",
                anchorHeroIds = setOf("WJ1", "WJ2"),
                links = listOf(
                    CuratedParentLink(GenealogyNode.NativeHero("WJ1"), GenealogyNode.Anonymous("placeholder:a"), ParentalRole.FATHER),
                    CuratedParentLink(GenealogyNode.Anonymous("placeholder:a"), GenealogyNode.NativeHero("WJ1"), ParentalRole.FATHER),
                ),
                sourceCitations = emptyList(),
                reviewNotes = "test",
            )
        }
        // Conflicting father.
        assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyCatalogue(
                version = "bad-father",
                familyName = "Bad",
                clanId = "GI1",
                anchorHeroIds = setOf("WJ1", "WJ2", "WJ3"),
                links = listOf(
                    CuratedParentLink(GenealogyNode.NativeHero("WJ1"), GenealogyNode.NativeHero("WJ2"), ParentalRole.FATHER),
                    CuratedParentLink(GenealogyNode.NativeHero("WJ1"), GenealogyNode.NativeHero("WJ3"), ParentalRole.FATHER),
                ),
                sourceCitations = emptyList(),
                reviewNotes = "test",
            )
        }
        // Unnecessary dangling anonymous node.
        assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyCatalogue(
                version = "bad-dangling",
                familyName = "Bad",
                clanId = "GI1",
                anchorHeroIds = setOf("WJ1"),
                links = listOf(
                    CuratedParentLink(GenealogyNode.NativeHero("WJ1"), GenealogyNode.Anonymous("placeholder:unused"), ParentalRole.FATHER),
                ),
                sourceCitations = emptyList(),
                reviewNotes = "test",
            )
        }
        assertNotNull(CuratedGenealogyCatalogue.CAO_V1.reviewNotes)
        assertTrue(CuratedGenealogyCatalogue.isPlaceholderId(CuratedGenealogyCatalogue.CAO_GRANDPARENT_ID))
        assertFalse(CuratedGenealogyCatalogue.isPlaceholderId(CuratedGenealogyCatalogue.CAO_CAO_ID))
    }

    @Test
    fun registryLoadsCaoAndXiahouJsonPacksWithFirstCousinOnceRemovedAndAllowsSecondCousins() {
        val packs = CuratedGenealogyRegistry.ALL_PACKS
        assertEquals(listOf("cao-v2", "xiahou-v1"), packs.map { it.version })

        val emptySnap = NativeFamilySnapshot(
            fathers = emptySet(), mothers = emptySet(), children = emptySet(), siblings = emptyMap(),
        )
        val fullAnchors = verifiedCaoProfile().anchorFamilies!!.toMutableMap().apply {
            // Extended Cao anchors
            put(HeroId("WJ10031"), emptySnap.copy(children = setOf(HeroId("WJ1014002")))) // Cao Hong
            put(HeroId("WJ10135"), emptySnap) // Cao Xiu
            // Xiahou anchors
            put(HeroId("WJ10034"), emptySnap.copy(children = setOf(HeroId("WJ10427")))) // Xiahou Dun
            put(HeroId("WJ10035"), emptySnap.copy(children = setOf(HeroId("WJ10215")))) // Xiahou Yuan
            put(HeroId("WJ10427"), emptySnap.copy(fathers = setOf(HeroId("WJ10034")))) // Xiahou Mao
            put(HeroId("WJ10215"), emptySnap.copy(fathers = setOf(HeroId("WJ10035")))) // Xiahou Ba
            put(HeroId("WJ10398"), emptySnap.copy(siblings = mapOf(HeroId("WJ10392") to SiblingRole.BROTHER))) // Xiahou Shang
            put(HeroId("WJ10392"), emptySnap.copy(siblings = mapOf(HeroId("WJ10398") to SiblingRole.BROTHER))) // Xiahou De
        }
        val profile = verifiedCaoProfile(overrideAnchors = fullAnchors)

        val nativeEdges = vanillaCaoAnchorEdges() + listOf(
            edge("WJ10104", "WJ10001", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS), // Cao Pi -> Cao Cao
            edge("WJ1014002", "WJ10031", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS), // Cao Shi -> Cao Hong
            edge("WJ10427", "WJ10034", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS), // Xiahou Mao -> Xiahou Dun
            edge("WJ10215", "WJ10035", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS), // Xiahou Ba -> Xiahou Yuan
            edge("WJ10398", "WJ10392", FamilyEdgeRole.BROTHER, FamilyEvidenceSlot.SIBLINGS),
            edge("WJ10392", "WJ10398", FamilyEdgeRole.BROTHER, FamilyEvidenceSlot.SIBLINGS),
        )

        val evidence = PreparedFamilyEvidence.prepare(
            campaignKey = campaign,
            cutoffDay = 1,
            edges = nativeEdges,
            scenarioId = "S10102",
            scenarioProfile = profile,
        )
        assertEquals(true, evidence.verification?.verified)
        assertEquals(listOf("cao-v2", "xiahou-v1"), evidence.verification?.catalogues?.map { it.version })

        // Cao Gen 2 cousins
        assertEquals(setOf(FamilyKinshipKind.FIRST_COUSIN), evidence.explain("WJ10001", "WJ10031").supportedPaths.map { it.kind }.toSet())
        assertEquals(setOf(FamilyKinshipKind.FIRST_COUSIN), evidence.explain("WJ10036", "WJ10031").supportedPaths.map { it.kind }.toSet())

        // Cao first cousins once removed (blocked)
        assertEquals(setOf(FamilyKinshipKind.PARENT_FIRST_COUSIN), evidence.explain("WJ10104", "WJ10036").supportedPaths.map { it.kind }.toSet())
        assertEquals(setOf(FamilyKinshipKind.FIRST_COUSIN_CHILD), evidence.explain("WJ10036", "WJ10104").supportedPaths.map { it.kind }.toSet())
        assertEquals(setOf(FamilyKinshipKind.FIRST_COUSIN_CHILD), evidence.explain("WJ10001", "WJ10135").supportedPaths.map { it.kind }.toSet())
        assertEquals(setOf(FamilyKinshipKind.PARENT_FIRST_COUSIN), evidence.explain("WJ10135", "WJ10001").supportedPaths.map { it.kind }.toSet())

        fun hero(id: String, name: String) = HeroSnapshot(heroId = HeroId(id), name = name)
        for (action in ProposalKind.entries) {
            val piRen = ProposalEligibility.check(hero("WJ10104", "Cao Pi"), hero("WJ10036", "Cao Ren"), action, null, evidence)
            assertEquals(ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP, piRen.decision)
            val caoXiu = ProposalEligibility.check(hero("WJ10001", "Cao Cao"), hero("WJ10135", "Cao Xiu"), action, null, evidence)
            assertEquals(ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP, caoXiu.decision)
        }

        // Cao Gen 3 second cousins (NOT blocked)
        assertTrue(evidence.explain("WJ10104", "WJ10135").supportedPaths.isEmpty())
        assertTrue(evidence.explain("WJ10104", "WJ1014002").supportedPaths.isEmpty())
        for (action in ProposalKind.entries) {
            assertEquals(
                ProposalFamilyDecision.ALLOWED,
                ProposalEligibility.check(hero("WJ10104", "Cao Pi"), hero("WJ1014002", "Cao Shi"), action, null, evidence).decision,
            )
        }

        // Xiahou tree: cousins, first cousins once removed (blocked in both directions, no leftover uncle path), second cousins (allowed)
        assertEquals(setOf(FamilyKinshipKind.FIRST_COUSIN), evidence.explain("WJ10034", "WJ10035").supportedPaths.map { it.kind }.toSet())
        assertEquals(setOf(FamilyKinshipKind.FIRST_COUSIN_CHILD), evidence.explain("WJ10035", "WJ10398").supportedPaths.map { it.kind }.toSet())
        assertEquals(setOf(FamilyKinshipKind.PARENT_FIRST_COUSIN), evidence.explain("WJ10398", "WJ10035").supportedPaths.map { it.kind }.toSet())
        assertEquals(setOf(FamilyKinshipKind.FIRST_COUSIN_CHILD), evidence.explain("WJ10034", "WJ10398").supportedPaths.map { it.kind }.toSet())
        assertEquals(setOf(FamilyKinshipKind.PARENT_FIRST_COUSIN), evidence.explain("WJ10398", "WJ10034").supportedPaths.map { it.kind }.toSet())
        assertEquals(setOf(FamilyKinshipKind.PARENT_FIRST_COUSIN), evidence.explain("WJ10427", "WJ10035").supportedPaths.map { it.kind }.toSet())
        assertEquals(setOf(FamilyKinshipKind.FIRST_COUSIN_CHILD), evidence.explain("WJ10035", "WJ10427").supportedPaths.map { it.kind }.toSet())
        assertEquals(setOf(FamilyKinshipKind.PARENT_FIRST_COUSIN), evidence.explain("WJ10215", "WJ10034").supportedPaths.map { it.kind }.toSet())
        assertTrue(evidence.explain("WJ10427", "WJ10215").supportedPaths.isEmpty(), "Second cousins Xiahou Mao <-> Xiahou Ba stay allowed")

        for (action in ProposalKind.entries) {
            assertEquals(ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP, ProposalEligibility.check(hero("WJ10035", "Xiahou Yuan"), hero("WJ10398", "Xiahou Shang"), action, null, evidence).decision)
            assertEquals(ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP, ProposalEligibility.check(hero("WJ10398", "Xiahou Shang"), hero("WJ10035", "Xiahou Yuan"), action, null, evidence).decision)
            assertEquals(ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP, ProposalEligibility.check(hero("WJ10427", "Xiahou Mao"), hero("WJ10035", "Xiahou Yuan"), action, null, evidence).decision)
            assertEquals(ProposalFamilyDecision.ALLOWED, ProposalEligibility.check(hero("WJ10427", "Xiahou Mao"), hero("WJ10215", "Xiahou Ba"), action, null, evidence).decision)
        }

        // Separate Cao and Xiahou trees: zero links between Cao and Xiahou
        assertTrue(evidence.explain("WJ10001", "WJ10034").supportedPaths.isEmpty())
        assertTrue(evidence.explain("WJ10104", "WJ10427").supportedPaths.isEmpty())

        // Pack isolation: valid Cao + invalid Xiahou enables only Cao; invalid Cao + valid Xiahou enables only Xiahou.
        val badXiahou = fullAnchors.toMutableMap().apply { put(HeroId("WJ10427"), emptySnap) }
        val onlyCao = VanillaCampaignVerifier.verifyAll(campaign, "S10102", 1, nativeEdges, scenarioProfile = verifiedCaoProfile(overrideAnchors = badXiahou))
        assertTrue(onlyCao.verified)
        assertEquals(listOf("cao-v2"), onlyCao.catalogues.map { it.version })

        val badCao = fullAnchors.toMutableMap().apply { put(HeroId("WJ10001"), emptySnap) }
        val onlyXiahou = VanillaCampaignVerifier.verifyAll(campaign, "S10102", 1, nativeEdges, scenarioProfile = verifiedCaoProfile(overrideAnchors = badCao))
        assertTrue(onlyXiahou.verified)
        assertEquals(listOf("xiahou-v1"), onlyXiahou.catalogues.map { it.version })

        // Legacy 5-anchor Cao profile activates cao-v1 via data-defined legacyVariants.
        val legacyCao = VanillaCampaignVerifier.verifyAll(campaign, "S10102", 1, vanillaCaoAnchorEdges(), scenarioProfile = verifiedCaoProfile())
        assertTrue(legacyCao.verified)
        assertEquals(listOf("cao-v1"), legacyCao.catalogues.map { it.version })
    }

    @Test
    fun maternalFirstCousinOnceRemovedStaysDescriptiveAndAllowedWhileDisputedAgnaticDefers() {
        fun hero(id: String, name: String) = HeroSnapshot(heroId = HeroId(id), name = name)

        // Maternal first cousin once removed: A -> mother M -> father GP -> GGP <- father U <- B
        val maternalEdges = listOf(
            edge("A", "M", FamilyEdgeRole.MOTHER, FamilyEvidenceSlot.MOTHERS),
            edge("M", "GP", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
            edge("GP", "GGP", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
            edge("U", "GGP", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
            edge("B", "U", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
        )
        val maternalEvidence = PreparedFamilyEvidence.prepare(campaign, 1, maternalEdges)
        assertEquals(setOf(FamilyKinshipKind.PARENT_FIRST_COUSIN), maternalEvidence.explain("A", "B").supportedPaths.map { it.kind }.toSet())
        assertFalse(maternalEvidence.hasConfirmedKinship("A", "B"))
        for (action in ProposalKind.entries) {
            assertEquals(ProposalFamilyDecision.ALLOWED, ProposalEligibility.check(hero("A", "A"), hero("B", "B"), action, null, maternalEvidence).decision)
            assertEquals(ProposalFamilyDecision.ALLOWED, ProposalEligibility.check(hero("B", "B"), hero("A", "A"), action, null, maternalEvidence).decision)
        }

        // Disputed agnatic first cousin once removed: A -> FA -> GPA -> (disputed GGP vs OTHER) <- FB <- B
        val disputedAgnaticEdges = listOf(
            edge("A", "FA", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
            edge("FA", "GPA", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
            edge("GPA", "GGP", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS, source = FamilyEvidenceSource.SCENARIO),
            edge("GPA", "OTHER_GGP", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS, source = FamilyEvidenceSource.LIVE),
            edge("FB", "GGP", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
            edge("B", "FB", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
        )
        val disputedEvidence = PreparedFamilyEvidence.prepare(campaign, 1, disputedAgnaticEdges)
        for (action in ProposalKind.entries) {
            assertEquals(ProposalFamilyDecision.DEFERRED_RELEVANT_DISPUTE, ProposalEligibility.check(hero("A", "A"), hero("B", "B"), action, null, disputedEvidence).decision)
            assertEquals(ProposalFamilyDecision.DEFERRED_RELEVANT_DISPUTE, ProposalEligibility.check(hero("B", "B"), hero("A", "A"), action, null, disputedEvidence).decision)
        }
    }
}
