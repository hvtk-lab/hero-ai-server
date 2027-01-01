package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.model.SiblingRole
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
import io.github.hvtklab.heroai.server.domain.social.FamilyKinshipResolver
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.CAO_BRANCH_PARENT_ID
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.CAO_CAO_ID
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.CAO_CHUN_ID
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.CAO_DE_ID
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.CAO_GENTRY_ID
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.CAO_GRANDPARENT_ID
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.CAO_HONG_ID
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.CAO_REN_ID
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.CAO_SONG_ID
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.CAO_PEI_FIXTURE
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.CAO_PEI_VERSION
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.CAO_XIU_ID
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.campaign
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.edge
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.vanillaCaoAnchorEdges
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.vanillaCaoClanEdges
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.verifiedCaoAndXiahouProfile
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.verifiedCaoProfile
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData.xiahouAnchorFamilies
import io.github.hvtklab.heroai.server.domain.social.model.EvidenceCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipKind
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
import kotlin.test.assertTrue

internal object CaoTestData {
    const val campaign = "camp-cao"
    const val CAO_PEI_VERSION = "cao-pei-v1"
    const val CAO_GENTRY_ID = "GI100715"
    const val CAO_SONG_ID = "WJ10819"
    const val CAO_CAO_ID = "WJ10001"
    const val CAO_DE_ID = "WJ10816"
    const val CAO_REN_ID = "WJ10036"
    const val CAO_CHUN_ID = "WJ10137"
    const val CAO_HONG_ID = "WJ10031"
    const val CAO_XIU_ID = "WJ10135"
    const val CAO_SHI_ID = "WJ1014002"
    const val CAO_PI_ID = "WJ10104"

    const val CAO_GRANDPARENT_ID = "placeholder:cao-pei-common-ancestor"
    const val CAO_BRANCH_PARENT_ID = "placeholder:cao-pei-ren-chun-father"
    const val CAO_HONG_PARENT_ID = "placeholder:cao-pei-hong-father"
    const val CAO_XIU_GP_ID = "placeholder:cao-pei-xiu-grandfather"
    const val CAO_XIU_PARENT_ID = "placeholder:cao-pei-xiu-father"

    val CAO_ANCHOR_HERO_IDS: Set<String> = linkedSetOf(
        CAO_SONG_ID,
        CAO_CAO_ID,
        CAO_DE_ID,
        CAO_REN_ID,
        CAO_CHUN_ID,
        CAO_HONG_ID,
        CAO_XIU_ID,
    )

    val CAO_PEI_FIXTURE = CuratedGenealogyCatalogue(
        id = "cao-pei",
        version = CAO_PEI_VERSION,
        familyName = "Cao of Pei",
        clanId = CAO_GENTRY_ID,
        anchorHeroIds = CAO_ANCHOR_HERO_IDS,
        requiredFatherLinks = listOf(
            CAO_CAO_ID to CAO_SONG_ID,
            CAO_DE_ID to CAO_SONG_ID,
        ),
        requiredSiblingPairs = listOf(
            CAO_CAO_ID to CAO_DE_ID,
            CAO_REN_ID to CAO_CHUN_ID,
        ),
        noFatherAnchors = linkedSetOf(CAO_SONG_ID, CAO_REN_ID, CAO_CHUN_ID, CAO_HONG_ID, CAO_XIU_ID),
        links = listOf(
            CuratedParentLink(GenealogyNode.NativeHero(CAO_SONG_ID), GenealogyNode.Anonymous(CAO_GRANDPARENT_ID), ParentalRole.FATHER),
            CuratedParentLink(GenealogyNode.Anonymous(CAO_BRANCH_PARENT_ID), GenealogyNode.Anonymous(CAO_GRANDPARENT_ID), ParentalRole.FATHER),
            CuratedParentLink(GenealogyNode.NativeHero(CAO_REN_ID), GenealogyNode.Anonymous(CAO_BRANCH_PARENT_ID), ParentalRole.FATHER),
            CuratedParentLink(GenealogyNode.NativeHero(CAO_CHUN_ID), GenealogyNode.Anonymous(CAO_BRANCH_PARENT_ID), ParentalRole.FATHER),
            CuratedParentLink(GenealogyNode.Anonymous(CAO_HONG_PARENT_ID), GenealogyNode.Anonymous(CAO_GRANDPARENT_ID), ParentalRole.FATHER),
            CuratedParentLink(GenealogyNode.NativeHero(CAO_HONG_ID), GenealogyNode.Anonymous(CAO_HONG_PARENT_ID), ParentalRole.FATHER),
            CuratedParentLink(GenealogyNode.Anonymous(CAO_XIU_GP_ID), GenealogyNode.Anonymous(CAO_GRANDPARENT_ID), ParentalRole.FATHER),
            CuratedParentLink(GenealogyNode.Anonymous(CAO_XIU_PARENT_ID), GenealogyNode.Anonymous(CAO_XIU_GP_ID), ParentalRole.FATHER),
            CuratedParentLink(GenealogyNode.NativeHero(CAO_XIU_ID), GenealogyNode.Anonymous(CAO_XIU_PARENT_ID), ParentalRole.FATHER),
        ),
        sourceCitations = listOf("Records of the Three Kingdoms, vols. 1 and 9"),
        reviewNotes = "Test fixture mirroring current cao-pei-v1 schema.",
    )

    val emptySnap = NativeFamilySnapshot(
        fathers = emptySet(),
        mothers = emptySet(),
        children = emptySet(),
        siblings = emptyMap(),
    )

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
        edge(CAO_CAO_ID, CAO_SONG_ID, FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS, campaignKey = campaignKey),
        edge(CAO_DE_ID, CAO_SONG_ID, FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS, campaignKey = campaignKey),
        edge(CAO_SONG_ID, CAO_CAO_ID, FamilyEdgeRole.CHILD, FamilyEvidenceSlot.CHILDREN, campaignKey = campaignKey),
        edge(CAO_SONG_ID, CAO_DE_ID, FamilyEdgeRole.CHILD, FamilyEvidenceSlot.CHILDREN, campaignKey = campaignKey),
        edge(CAO_CAO_ID, CAO_DE_ID, FamilyEdgeRole.BROTHER, FamilyEvidenceSlot.SIBLINGS, campaignKey = campaignKey),
        edge(CAO_DE_ID, CAO_CAO_ID, FamilyEdgeRole.BROTHER, FamilyEvidenceSlot.SIBLINGS, campaignKey = campaignKey),
        edge(CAO_REN_ID, CAO_CHUN_ID, FamilyEdgeRole.BROTHER, FamilyEvidenceSlot.SIBLINGS, campaignKey = campaignKey),
        edge(CAO_CHUN_ID, CAO_REN_ID, FamilyEdgeRole.BROTHER, FamilyEvidenceSlot.SIBLINGS, campaignKey = campaignKey),
    )

    fun vanillaCaoClanEdges(campaignKey: String = campaign): List<OrganizationEvidenceEdgeEntity> =
        CAO_ANCHOR_HERO_IDS.map { heroId ->
            OrganizationEvidenceEdgeEntity(
                campaignKey = campaignKey,
                organizationScope = OrganizationScope.CLAN,
                organizationId = CAO_GENTRY_ID,
                source = OrganizationEvidenceSource.SCENARIO,
                slot = OrganizationEvidenceSlot.CLAN_MEMBERS,
                heroId = heroId,
                role = OrganizationEdgeRole.CLAN_MEMBER,
                observedDay = 1,
            )
        }

    fun fiveOriginalCaoAnchorFamilies(): Map<HeroId, NativeFamilySnapshot> = mapOf(
        HeroId(CAO_CAO_ID) to NativeFamilySnapshot(
            fathers = setOf(HeroId(CAO_SONG_ID)),
            mothers = emptySet(),
            children = emptySet(),
            siblings = mapOf(HeroId(CAO_DE_ID) to SiblingRole.SIBLING),
        ),
        HeroId(CAO_DE_ID) to NativeFamilySnapshot(
            fathers = setOf(HeroId(CAO_SONG_ID)),
            mothers = emptySet(),
            children = emptySet(),
            siblings = mapOf(HeroId(CAO_CAO_ID) to SiblingRole.SIBLING),
        ),
        HeroId(CAO_SONG_ID) to NativeFamilySnapshot(
            fathers = emptySet(),
            mothers = emptySet(),
            children = setOf(HeroId(CAO_CAO_ID), HeroId(CAO_DE_ID)),
            siblings = emptyMap(),
        ),
        HeroId(CAO_REN_ID) to NativeFamilySnapshot(
            fathers = emptySet(),
            mothers = emptySet(),
            children = emptySet(),
            siblings = mapOf(HeroId(CAO_CHUN_ID) to SiblingRole.SIBLING),
        ),
        HeroId(CAO_CHUN_ID) to NativeFamilySnapshot(
            fathers = emptySet(),
            mothers = emptySet(),
            children = emptySet(),
            siblings = mapOf(HeroId(CAO_REN_ID) to SiblingRole.SIBLING),
        ),
    )

    fun caoAnchorFamilies(): Map<HeroId, NativeFamilySnapshot> =
        fiveOriginalCaoAnchorFamilies().toMutableMap().apply {
            put(HeroId(CAO_HONG_ID), emptySnap.copy(children = setOf(HeroId(CAO_SHI_ID))))
            put(HeroId(CAO_XIU_ID), emptySnap)
        }

    fun xiahouAnchorFamilies(): Map<HeroId, NativeFamilySnapshot> = mapOf(
        HeroId("WJ10034") to emptySnap.copy(children = setOf(HeroId("WJ10427"))), // Xiahou Dun
        HeroId("WJ10035") to emptySnap.copy(children = setOf(HeroId("WJ10215"))), // Xiahou Yuan
        HeroId("WJ10427") to emptySnap.copy(fathers = setOf(HeroId("WJ10034"))), // Xiahou Mao
        HeroId("WJ10215") to emptySnap.copy(fathers = setOf(HeroId("WJ10035"))), // Xiahou Ba
        HeroId("WJ10398") to emptySnap.copy(siblings = mapOf(HeroId("WJ10392") to SiblingRole.BROTHER)), // Xiahou Shang
        HeroId("WJ10392") to emptySnap.copy(siblings = mapOf(HeroId("WJ10398") to SiblingRole.BROTHER)), // Xiahou De
    )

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
        anchorFamilies = overrideAnchors ?: caoAnchorFamilies(),
    )

    fun verifiedCaoAndXiahouProfile(
        overrideAnchors: Map<HeroId, NativeFamilySnapshot>? = null,
    ) = verifiedCaoProfile(overrideAnchors = overrideAnchors ?: (caoAnchorFamilies() + xiahouAnchorFamilies()))
}

class CuratedGenealogyAndVerifierTest {
    @Test
    fun all23VanillaScenariosVerifyAndProduceExplicitCaoRelationships() {
        assertEquals(23, VanillaCampaignVerifier.VERIFIED_VANILLA_SCENARIO_IDS.size)
        val anchors = vanillaCaoAnchorEdges()
        val clanEdges = vanillaCaoClanEdges()
        val clanCov = listOf(
            OrganizationEvidenceCoverageEntity(
                campaignKey = campaign,
                organizationScope = OrganizationScope.CLAN,
                organizationId = CAO_GENTRY_ID,
                source = OrganizationEvidenceSource.SCENARIO,
                slot = OrganizationEvidenceSlot.CLAN_MEMBERS,
                status = EvidenceCoverageStatus.PRESENT,
                observedDay = 1,
            ),
        )
        val profile = verifiedCaoProfile()
        for (scenarioId in VanillaCampaignVerifier.VERIFIED_VANILLA_SCENARIO_IDS) {
            val result = VanillaCampaignVerifier.verify(
                campaign, scenarioId, 1, anchors, clanEdges, clanCov,
                catalogue = CAO_PEI_FIXTURE,
                scenarioProfile = profile,
            )
            assertTrue(result.verified, "Expected $scenarioId to verify, got ${result.reason}")
            assertEquals(CAO_PEI_VERSION, result.catalogueVersion)
        }
        // Deceased Cao De and Cao Song absent from DB edges still verify via runtime scenarioProfile.
        val showOnly = anchors.filter { it.ownerId != CAO_DE_ID && it.ownerId != CAO_SONG_ID }
        assertTrue(
            VanillaCampaignVerifier.verify(
                campaign, "S10102", 1, showOnly,
                catalogue = CAO_PEI_FIXTURE,
                scenarioProfile = profile,
            ).verified,
        )

        val curatedEdges = anchors + CAO_PEI_FIXTURE.toReadOnlyEdges(campaign)
        assertTrue(CAO_PEI_FIXTURE.toReadOnlyEdges(campaign).all {
            it.source == FamilyEvidenceSource.CURATED_HISTORICAL
        })

        // Verify explicit expected kinds for first cousins, uncle-nephew, and first cousins once removed.
        for ((a, b) in listOf(
            CAO_CAO_ID to CAO_REN_ID,
            CAO_CAO_ID to CAO_CHUN_ID,
            CAO_DE_ID to CAO_REN_ID,
            CAO_DE_ID to CAO_CHUN_ID,
            CAO_CAO_ID to CAO_HONG_ID,
            CAO_DE_ID to CAO_HONG_ID,
            CAO_REN_ID to CAO_HONG_ID,
            CAO_CHUN_ID to CAO_HONG_ID,
        )) {
            val exp = FamilyKinshipResolver.resolve(campaign, a, b, 1, curatedEdges)
            assertEquals(setOf(FamilyKinshipKind.FIRST_COUSIN), exp.supportedPaths.map { it.kind }.toSet())
            assertTrue(
                exp.supportedPaths.flatMap { it.steps }.flatMap { it.evidence }
                    .any { it.source == FamilyEvidenceSource.CURATED_HISTORICAL },
            )
        }
        for (nephew in listOf(CAO_REN_ID, CAO_CHUN_ID, CAO_HONG_ID)) {
            val forward = FamilyKinshipResolver.resolve(campaign, CAO_SONG_ID, nephew, 1, curatedEdges)
            val reverse = FamilyKinshipResolver.resolve(campaign, nephew, CAO_SONG_ID, 1, curatedEdges)
            assertEquals(setOf(FamilyKinshipKind.SIBLING_CHILD), forward.supportedPaths.map { it.kind }.toSet())
            assertEquals(setOf(FamilyKinshipKind.PARENT_SIBLING), reverse.supportedPaths.map { it.kind }.toSet())
        }
        for (elder in listOf(CAO_CAO_ID, CAO_DE_ID, CAO_REN_ID, CAO_CHUN_ID, CAO_HONG_ID)) {
            val forward = FamilyKinshipResolver.resolve(campaign, elder, CAO_XIU_ID, 1, curatedEdges)
            val reverse = FamilyKinshipResolver.resolve(campaign, CAO_XIU_ID, elder, 1, curatedEdges)
            assertEquals(setOf(FamilyKinshipKind.FIRST_COUSIN_CHILD), forward.supportedPaths.map { it.kind }.toSet())
            assertEquals(setOf(FamilyKinshipKind.PARENT_FIRST_COUSIN), reverse.supportedPaths.map { it.kind }.toSet())
        }

        // Existing sibling pairs keep UNRESOLVED certainty.
        val caoSiblings = FamilyKinshipResolver.resolve(campaign, CAO_CAO_ID, CAO_DE_ID, 1, curatedEdges)
        assertTrue(caoSiblings.supportedPaths.all { it.kind == FamilyKinshipKind.SIBLING && it.siblingCertainty == SiblingCertainty.UNRESOLVED })
        val renChunSiblings = FamilyKinshipResolver.resolve(campaign, CAO_REN_ID, CAO_CHUN_ID, 1, curatedEdges)
        assertTrue(renChunSiblings.supportedPaths.all { it.kind == FamilyKinshipKind.SIBLING && it.siblingCertainty == SiblingCertainty.UNRESOLVED })
    }

    @Test
    fun rejectsUnknownScenariosAndModifiedCopiesReusingVanillaIds() {
        val anchors = vanillaCaoAnchorEdges()
        val profile = verifiedCaoProfile()
        val unknown = VanillaCampaignVerifier.verify(campaign, "S99999", 1, anchors, catalogue = CAO_PEI_FIXTURE, scenarioProfile = profile)
        assertFalse(unknown.verified)
        assertEquals(VanillaVerificationFailure.UNSUPPORTED_SCENARIO, unknown.failure)

        val missingProfile = VanillaCampaignVerifier.verify(campaign, "S10102", 1, anchors, catalogue = CAO_PEI_FIXTURE, scenarioProfile = null)
        assertFalse(missingProfile.verified)
        assertEquals(VanillaVerificationFailure.MISSING_SCENARIO_PROFILE, missingProfile.failure)

        val badProfile = VanillaCampaignVerifier.verify(campaign, "S10102", 1, anchors, catalogue = CAO_PEI_FIXTURE, scenarioProfile = verifiedCaoProfile(profileId = "mod-1"))
        assertFalse(badProfile.verified)
        assertEquals(VanillaVerificationFailure.UNVERIFIED_PROFILE, badProfile.failure)

        val badHash = VanillaCampaignVerifier.verify(campaign, "S10102", 1, anchors, catalogue = CAO_PEI_FIXTURE, scenarioProfile = verifiedCaoProfile(heroSha = "bad"))
        assertFalse(badHash.verified)
        assertEquals(VanillaVerificationFailure.CATALOGUE_HASH_MISMATCH, badHash.failure)

        // Runtime override leaving installed files untouched (Cao De given alternate father).
        val runtimeOverride = profile.anchorFamilies!!.toMutableMap().apply {
            put(
                HeroId(CAO_DE_ID),
                NativeFamilySnapshot(
                    fathers = setOf(HeroId("WJ99999")),
                    mothers = emptySet(),
                    children = emptySet(),
                    siblings = mapOf(HeroId(CAO_CAO_ID) to SiblingRole.SIBLING),
                ),
            )
        }
        val overrideRes = VanillaCampaignVerifier.verify(campaign, "S10102", 1, emptyList(), catalogue = CAO_PEI_FIXTURE, scenarioProfile = verifiedCaoProfile(overrideAnchors = runtimeOverride))
        assertFalse(overrideRes.verified)
        assertEquals(VanillaVerificationFailure.MISSING_RUNTIME_ANCHOR_LINK, overrideRes.failure)

        // Valid hashes + stored SCENARIO links + empty loaded runtime anchors MUST FAIL.
        val emptyAnchors = CaoTestData.CAO_ANCHOR_HERO_IDS.associate { HeroId(it) to CaoTestData.emptySnap }
        val emptyRuntimeResult = VanillaCampaignVerifier.verify(
            campaign, "S10102", 1, anchors,
            catalogue = CAO_PEI_FIXTURE,
            scenarioProfile = verifiedCaoProfile(overrideAnchors = emptyAnchors),
        )
        assertFalse(emptyRuntimeResult.verified, "Stored SCENARIO links must never mask empty runtime anchors")
        assertEquals(VanillaVerificationFailure.MISSING_RUNTIME_ANCHOR_LINK, emptyRuntimeResult.failure)

        // One missing link (drop Cao De's father link) -> fails even with full stored anchors.
        val missingOneLink = profile.anchorFamilies!!.toMutableMap().apply {
            put(
                HeroId(CAO_DE_ID),
                NativeFamilySnapshot(
                    fathers = emptySet(),
                    mothers = emptySet(),
                    children = emptySet(),
                    siblings = mapOf(HeroId(CAO_CAO_ID) to SiblingRole.SIBLING),
                ),
            )
            put(
                HeroId(CAO_SONG_ID),
                NativeFamilySnapshot(
                    fathers = emptySet(),
                    mothers = emptySet(),
                    children = setOf(HeroId(CAO_CAO_ID)),
                    siblings = emptyMap(),
                ),
            )
        }
        assertFalse(
            VanillaCampaignVerifier.verify(
                campaign, "S10102", 1, anchors,
                catalogue = CAO_PEI_FIXTURE,
                scenarioProfile = verifiedCaoProfile(overrideAnchors = missingOneLink),
            ).verified,
        )

        val de = HeroId(CAO_DE_ID)
        val song = HeroId(CAO_SONG_ID)
        for (mother in listOf(emptySet(), setOf(song))) {
            val loaded = profile.anchorFamilies!!.toMutableMap()
            loaded[de] = loaded.getValue(de).copy(fathers = emptySet(), mothers = mother)
            for (stored in listOf(emptyList(), anchors)) {
                assertFalse(
                    VanillaCampaignVerifier.verify(
                        campaign, "S10102", 1, stored,
                        catalogue = CAO_PEI_FIXTURE,
                        scenarioProfile = verifiedCaoProfile(overrideAnchors = loaded),
                    ).verified,
                    "A reverse child entry cannot prove a directed father slot",
                )
            }
        }

        // Mod reusing S10102 and hero IDs but giving Cao Ren an alternate scenario father.
        val modified = anchors + edge(CAO_REN_ID, "WJ99999", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS)
        val modResult = VanillaCampaignVerifier.verify(campaign, "S10102", 1, modified, catalogue = CAO_PEI_FIXTURE, scenarioProfile = profile)
        assertFalse(modResult.verified)
        assertEquals(VanillaVerificationFailure.CONTRADICTING_ANCHOR_FATHER, modResult.failure)
        assertNull(modResult.catalogue)

        // Mod removing Cao Ren from GI100715 clan membership.
        val alteredClan = vanillaCaoClanEdges().filterNot { it.heroId == CAO_REN_ID }
        val clanResult = VanillaCampaignVerifier.verify(campaign, "S10102", 1, anchors, alteredClan, catalogue = CAO_PEI_FIXTURE, scenarioProfile = profile)
        assertFalse(clanResult.verified)
        assertEquals(VanillaVerificationFailure.CLAN_ANCHOR_MISMATCH, clanResult.failure)

        // A verified session never enables a second campaign with missing/unverified proof.
        val otherCampaign = "camp-mod"
        assertTrue(VanillaCampaignVerifier.verify(campaign, "S10102", 1, anchors, catalogue = CAO_PEI_FIXTURE, scenarioProfile = profile).verified)
        assertFalse(VanillaCampaignVerifier.verify(otherCampaign, "S10102", 1, vanillaCaoAnchorEdges(otherCampaign), catalogue = CAO_PEI_FIXTURE, scenarioProfile = null).verified)
    }

    @Test
    fun r2MissingOrContradictingExtendedCaoAnchorNeverActivatesLegacyVariant() {
        val nativeEdges = vanillaCaoAnchorEdges() + listOf(
            edge("WJ10427", "WJ10034", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
            edge("WJ10215", "WJ10035", FamilyEdgeRole.FATHER, FamilyEvidenceSlot.FATHERS),
            edge("WJ10398", "WJ10392", FamilyEdgeRole.BROTHER, FamilyEvidenceSlot.SIBLINGS),
            edge("WJ10392", "WJ10398", FamilyEdgeRole.BROTHER, FamilyEvidenceSlot.SIBLINGS),
        )

        // 5-anchor-only Cao profile cannot activate Cao even when combined with valid Xiahou.
        val fiveOnly = verifiedCaoProfile(overrideAnchors = CaoTestData.fiveOriginalCaoAnchorFamilies() + xiahouAnchorFamilies())
        val fiveOnlyResult = VanillaCampaignVerifier.verifyAll(campaign, "S10102", 1, nativeEdges, scenarioProfile = fiveOnly)
        assertTrue(fiveOnlyResult.verified)
        assertEquals(listOf("xiahou-qiao-v1"), fiveOnlyResult.catalogues.map { it.version })

        // Original 5 valid Cao anchors, omit Cao Xiu, give Cao Hong an unexpected father, keep Xiahou valid.
        val hongContradiction = CaoTestData.fiveOriginalCaoAnchorFamilies().toMutableMap().apply {
            put(HeroId(CAO_HONG_ID), CaoTestData.emptySnap.copy(fathers = setOf(HeroId("WJ99999"))))
        } + xiahouAnchorFamilies()
        val res1 = VanillaCampaignVerifier.verifyAll(
            campaign, "S10102", 1, nativeEdges,
            scenarioProfile = verifiedCaoProfile(overrideAnchors = hongContradiction),
        )
        assertTrue(res1.verified)
        assertEquals(listOf("xiahou-qiao-v1"), res1.catalogues.map { it.version })
        val caoCheck1 = VanillaCampaignVerifier.verify(
            campaign, "S10102", 1, nativeEdges,
            catalogue = CAO_PEI_FIXTURE,
            scenarioProfile = verifiedCaoProfile(overrideAnchors = hongContradiction),
        )
        assertFalse(caoCheck1.verified)
        assertEquals(VanillaVerificationFailure.MISSING_RUNTIME_ANCHORS, caoCheck1.failure)

        // Reverse: omit Cao Hong, give Cao Xiu an unexpected father, keep Xiahou valid.
        val xiuContradiction = CaoTestData.fiveOriginalCaoAnchorFamilies().toMutableMap().apply {
            put(HeroId(CAO_XIU_ID), CaoTestData.emptySnap.copy(fathers = setOf(HeroId("WJ99998"))))
        } + xiahouAnchorFamilies()
        val res2 = VanillaCampaignVerifier.verifyAll(
            campaign, "S10102", 1, nativeEdges,
            scenarioProfile = verifiedCaoProfile(overrideAnchors = xiuContradiction),
        )
        assertTrue(res2.verified)
        assertEquals(listOf("xiahou-qiao-v1"), res2.catalogues.map { it.version })

        // Both families failing leaves native-only evidence working cleanly.
        val bothInvalid = VanillaCampaignVerifier.verifyAll(
            campaign, "S10102", 1, nativeEdges,
            scenarioProfile = verifiedCaoProfile(overrideAnchors = emptyMap()),
        )
        assertFalse(bothInvalid.verified)
        assertEquals(VanillaVerificationFailure.MISSING_RUNTIME_ANCHORS, bothInvalid.failure)
    }

    @Test
    fun anchorNamesDocumentNativeIdsAndOldArraysAreRejected() {
        val pack = """
            {
              "id": "sun-wu",
              "version": "sun-wu-v1",
              "familyName": "Sun of Wu",
              "clanId": "GI999999",
              "anchors": {"WJ20001": "Sun Jian", "WJ20002": "Sun Ce"},
              "curatedLinks": [
                { "child": "WJ20001", "parent": "placeholder:sun-wu-common-ancestor" },
                { "child": "WJ20002", "parent": "placeholder:sun-wu-common-ancestor" }
              ],
              "sourceCitations": ["Synthetic test data"],
              "reviewNotes": "Names are documentation only."
            }
        """.trimIndent()
        fun decode(text: String) = CuratedGenealogyRegistry.decodePack("sun-wu.json", text)

        val decoded = decode(pack)
        assertEquals(setOf("WJ20001", "WJ20002"), decoded.anchorHeroIds)
        assertEquals(decoded, decode(pack.replace("Sun Jian", "Another name")))

        val blank = assertFailsWith<IllegalArgumentException> { decode(pack.replace("Sun Jian", "  ")) }
        assertTrue(blank.message.orEmpty().contains("WJ20001"))
        assertTrue(blank.message.orEmpty().contains("sun-wu.json"))

        val oldFormat = pack.replace(
            """"anchors": {"WJ20001": "Sun Jian", "WJ20002": "Sun Ce"}""",
            """"anchorHeroIds": ["WJ20001", "WJ20002"]""",
        )
        val obsolete = assertFailsWith<IllegalArgumentException> { decode(oldFormat) }
        assertTrue(obsolete.message.orEmpty().contains("anchorHeroIds"))
    }

    @Test
    fun r3AndStrictPackValidationRejectIncompleteMalformedLegacyAndCollidingPacks() {
        // R3: Two synthetic native heroes with shared placeholder father, no anchors or required links.
        val r3Json = """
            {
              "id": "sun-wu",
              "version": "sun-wu-v1",
              "familyName": "Sun of Wu",
              "clanId": "GI999999",
              "anchors": {},
              "curatedLinks": [
                { "child": "WJ20001", "parent": "placeholder:sun-p-1", "role": "FATHER" },
                { "child": "WJ20002", "parent": "placeholder:sun-p-1", "role": "FATHER" }
              ],
              "sourceCitations": ["synthetic"],
              "reviewNotes": "R3 regression"
            }
        """.trimIndent()
        val r3Err = assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyRegistry.decodePack("sun-wu.json", r3Json)
        }
        assertTrue(r3Err.message.orEmpty().contains("sun-wu.json"), "Expected filename in error: ${r3Err.message}")
        assertTrue(r3Err.message.orEmpty().contains("anchors"), "Expected missing declaration in error: ${r3Err.message}")

        // Partial declaration omitting one native endpoint must fail with filename and undeclared ID.
        val partialJson = """
            {
              "id": "sun-wu",
              "version": "sun-wu-v1",
              "familyName": "Sun of Wu",
              "clanId": "GI999999",
              "anchors": {"WJ20001": "Sun Jian"},
              "curatedLinks": [
                { "child": "WJ20001", "parent": "placeholder:sun-p-1", "role": "FATHER" },
                { "child": "WJ20002", "parent": "placeholder:sun-p-1", "role": "FATHER" }
              ],
              "sourceCitations": ["synthetic"],
              "reviewNotes": "partial anchor test"
            }
        """.trimIndent()
        val partialErr = assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyRegistry.decodePack("sun-wu.json", partialJson)
        }
        assertTrue(partialErr.message.orEmpty().contains("sun-wu.json"))
        assertTrue(partialErr.message.orEmpty().contains("WJ20002"))

        // Obsolete legacyVariants field fails strictly even though shared wire ContractJson ignores unknown keys.
        val legacyFieldJson = """
            {
              "id": "sun-wu",
              "version": "sun-wu-v1",
              "familyName": "Sun of Wu",
              "clanId": "GI999999",
              "anchors": {"WJ20001": "Sun Jian", "WJ20002": "Sun Ce"},
              "curatedLinks": [
                { "child": "WJ20001", "parent": "placeholder:sun-p-1", "role": "FATHER" },
                { "child": "WJ20002", "parent": "placeholder:sun-p-1", "role": "FATHER" }
              ],
              "sourceCitations": ["synthetic"],
              "reviewNotes": "legacy key test",
              "legacyVariants": []
            }
        """.trimIndent()
        val legacyErr = assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyRegistry.decodePack("sun-legacy.json", legacyFieldJson)
        }
        assertTrue(legacyErr.message.orEmpty().contains("sun-legacy.json"))
        assertTrue(legacyErr.message.orEmpty().contains("legacyVariants"))

        // Unsorted or duplicate index entries fail fast.
        assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyRegistry.decodePackFileNames("""["xiahou-qiao.json", "cao-pei.json"]""")
        }
        assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyRegistry.decodePackFileNames("""["cao-pei.json", "cao-pei.json"]""")
        }

        // Cross-pack placeholder collision between two current packs fails fast.
        val packA = CuratedGenealogyCatalogue(
            id = "alpha", version = "alpha-v1", familyName = "Alpha", clanId = "GI1",
            anchorHeroIds = setOf("WJ1", "WJ2"),
            links = listOf(
                CuratedParentLink(GenealogyNode.NativeHero("WJ1"), GenealogyNode.Anonymous("placeholder:shared-ph"), ParentalRole.FATHER),
                CuratedParentLink(GenealogyNode.NativeHero("WJ2"), GenealogyNode.Anonymous("placeholder:shared-ph"), ParentalRole.FATHER),
            ),
            sourceCitations = emptyList(), reviewNotes = "test",
        )
        val packB = CuratedGenealogyCatalogue(
            id = "beta", version = "beta-v1", familyName = "Beta", clanId = "GI2",
            anchorHeroIds = setOf("WJ3", "WJ4"),
            links = listOf(
                CuratedParentLink(GenealogyNode.NativeHero("WJ3"), GenealogyNode.Anonymous("placeholder:shared-ph"), ParentalRole.FATHER),
                CuratedParentLink(GenealogyNode.NativeHero("WJ4"), GenealogyNode.Anonymous("placeholder:shared-ph"), ParentalRole.FATHER),
            ),
            sourceCitations = emptyList(), reviewNotes = "test",
        )
        val colErr = assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyRegistry.validatePacks(listOf(packA, packB))
        }
        assertTrue(colErr.message.orEmpty().contains("placeholder:shared-ph"))

        // Required father / sibling / noFather consistency and self-loop checks.
        assertFailsWith<IllegalArgumentException> {
            CAO_PEI_FIXTURE.validate(knownRealHeroIds = setOf(CAO_GRANDPARENT_ID))
        }
        assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyCatalogue(
                version = "bad-req-father-undeclared", familyName = "Bad", clanId = "GI1",
                anchorHeroIds = setOf("WJ1"),
                requiredFatherLinks = listOf("WJ1" to "WJ2"),
                links = emptyList(), sourceCitations = emptyList(), reviewNotes = "test",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyCatalogue(
                version = "bad-req-father-self", familyName = "Bad", clanId = "GI1",
                anchorHeroIds = setOf("WJ1"),
                requiredFatherLinks = listOf("WJ1" to "WJ1"),
                links = emptyList(), sourceCitations = emptyList(), reviewNotes = "test",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyCatalogue(
                version = "bad-req-father-conflict", familyName = "Bad", clanId = "GI1",
                anchorHeroIds = setOf("WJ1", "WJ2", "WJ3"),
                requiredFatherLinks = listOf("WJ1" to "WJ2", "WJ1" to "WJ3"),
                links = emptyList(), sourceCitations = emptyList(), reviewNotes = "test",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyCatalogue(
                version = "bad-nofather-overlap", familyName = "Bad", clanId = "GI1",
                anchorHeroIds = setOf("WJ1", "WJ2"),
                requiredFatherLinks = listOf("WJ1" to "WJ2"),
                noFatherAnchors = setOf("WJ1"),
                links = emptyList(), sourceCitations = emptyList(), reviewNotes = "test",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyCatalogue(
                version = "bad-sibling-self", familyName = "Bad", clanId = "GI1",
                anchorHeroIds = setOf("WJ1"),
                requiredSiblingPairs = listOf("WJ1" to "WJ1"),
                links = emptyList(), sourceCitations = emptyList(), reviewNotes = "test",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyCatalogue(
                version = "bad-cycle", familyName = "Bad", clanId = "GI1",
                anchorHeroIds = setOf("WJ1", "WJ2"),
                links = listOf(
                    CuratedParentLink(GenealogyNode.NativeHero("WJ1"), GenealogyNode.Anonymous("placeholder:a"), ParentalRole.FATHER),
                    CuratedParentLink(GenealogyNode.Anonymous("placeholder:a"), GenealogyNode.NativeHero("WJ1"), ParentalRole.FATHER),
                ),
                sourceCitations = emptyList(), reviewNotes = "test",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyCatalogue(
                version = "bad-father", familyName = "Bad", clanId = "GI1",
                anchorHeroIds = setOf("WJ1", "WJ2", "WJ3"),
                links = listOf(
                    CuratedParentLink(GenealogyNode.NativeHero("WJ1"), GenealogyNode.NativeHero("WJ2"), ParentalRole.FATHER),
                    CuratedParentLink(GenealogyNode.NativeHero("WJ1"), GenealogyNode.NativeHero("WJ3"), ParentalRole.FATHER),
                ),
                sourceCitations = emptyList(), reviewNotes = "test",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CuratedGenealogyCatalogue(
                version = "bad-dangling", familyName = "Bad", clanId = "GI1",
                anchorHeroIds = setOf("WJ1"),
                links = listOf(
                    CuratedParentLink(GenealogyNode.NativeHero("WJ1"), GenealogyNode.Anonymous("placeholder:unused"), ParentalRole.FATHER),
                ),
                sourceCitations = emptyList(), reviewNotes = "test",
            )
        }
        assertNotNull(CAO_PEI_FIXTURE.reviewNotes)
        assertTrue(CuratedGenealogyCatalogue.isPlaceholderId(CAO_GRANDPARENT_ID))
        assertFalse(CuratedGenealogyCatalogue.isPlaceholderId(CAO_CAO_ID))
    }

    @Test
    fun registryDiscoversPacksInSortedOrderAndValidatesEveryRegisteredPack() {
        val packFiles = CuratedGenealogyRegistry.loadPackFileNames()
        assertEquals(packFiles.sorted(), packFiles)
        assertTrue(packFiles.containsAll(listOf("cao-pei.json", "xiahou-qiao.json")))

        val packs = CuratedGenealogyRegistry.ALL_PACKS
        assertEquals(packFiles, packs.map { "${it.id}.json" })
        val versions = packs.map { it.version }.toSet()
        assertTrue(versions.containsAll(listOf("cao-pei-v1", "xiahou-qiao-v1")))

        // Every discovered pack must independently validate and emit only CURATED_HISTORICAL edges.
        for (pack in packs) {
            pack.validate()
            assertTrue(pack.toReadOnlyEdges(campaign).all { it.source == FamilyEvidenceSource.CURATED_HISTORICAL })
        }

        // Same-pack check must never match heroes across unrelated families.
        assertTrue(CuratedGenealogyRegistry.sharesPack(CAO_CAO_ID, CAO_REN_ID))
        assertTrue(CuratedGenealogyRegistry.sharesPack("WJ10034", "WJ10035"))
        assertFalse(CuratedGenealogyRegistry.sharesPack(CAO_CAO_ID, "WJ10034"))

        val profile = verifiedCaoAndXiahouProfile()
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
        val activeVersions = evidence.verification?.catalogues?.map { it.version }.orEmpty()
        assertTrue(activeVersions.containsAll(listOf("cao-pei-v1", "xiahou-qiao-v1")))

        // Cao Gen 2 cousins
        assertEquals(setOf(FamilyKinshipKind.FIRST_COUSIN), evidence.explain("WJ10001", "WJ10031").supportedPaths.map { it.kind }.toSet())
        assertEquals(setOf(FamilyKinshipKind.FIRST_COUSIN), evidence.explain("WJ10036", "WJ10031").supportedPaths.map { it.kind }.toSet())

        // Cao first cousins once removed (blocked in both directions across all 3 actions)
        assertEquals(setOf(FamilyKinshipKind.PARENT_FIRST_COUSIN), evidence.explain("WJ10104", "WJ10036").supportedPaths.map { it.kind }.toSet())
        assertEquals(setOf(FamilyKinshipKind.FIRST_COUSIN_CHILD), evidence.explain("WJ10036", "WJ10104").supportedPaths.map { it.kind }.toSet())
        assertEquals(setOf(FamilyKinshipKind.FIRST_COUSIN_CHILD), evidence.explain("WJ10001", "WJ10135").supportedPaths.map { it.kind }.toSet())
        assertEquals(setOf(FamilyKinshipKind.PARENT_FIRST_COUSIN), evidence.explain("WJ10135", "WJ10001").supportedPaths.map { it.kind }.toSet())

        fun hero(id: String, name: String) = HeroSnapshot(heroId = HeroId(id), name = name)
        for (action in ProposalKind.entries) {
            assertEquals(ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP, ProposalEligibility.check(hero("WJ10104", "Cao Pi"), hero("WJ10036", "Cao Ren"), action, false, evidence).decision)
            assertEquals(ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP, ProposalEligibility.check(hero("WJ10036", "Cao Ren"), hero("WJ10104", "Cao Pi"), action, false, evidence).decision)
            assertEquals(ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP, ProposalEligibility.check(hero("WJ10001", "Cao Cao"), hero("WJ10135", "Cao Xiu"), action, false, evidence).decision)
            assertEquals(ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP, ProposalEligibility.check(hero("WJ10135", "Cao Xiu"), hero("WJ10001", "Cao Cao"), action, false, evidence).decision)
        }

        // Cao Gen 3 second cousins (NOT blocked)
        assertTrue(evidence.explain("WJ10104", "WJ10135").supportedPaths.isEmpty())
        assertTrue(evidence.explain("WJ10104", "WJ1014002").supportedPaths.isEmpty())
        for (action in ProposalKind.entries) {
            assertEquals(
                ProposalFamilyDecision.ALLOWED,
                ProposalEligibility.check(hero("WJ10104", "Cao Pi"), hero("WJ1014002", "Cao Shi"), action, false, evidence).decision,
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
            assertEquals(ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP, ProposalEligibility.check(hero("WJ10035", "Xiahou Yuan"), hero("WJ10398", "Xiahou Shang"), action, false, evidence).decision)
            assertEquals(ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP, ProposalEligibility.check(hero("WJ10398", "Xiahou Shang"), hero("WJ10035", "Xiahou Yuan"), action, false, evidence).decision)
            assertEquals(ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP, ProposalEligibility.check(hero("WJ10427", "Xiahou Mao"), hero("WJ10035", "Xiahou Yuan"), action, false, evidence).decision)
            assertEquals(ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP, ProposalEligibility.check(hero("WJ10035", "Xiahou Yuan"), hero("WJ10427", "Xiahou Mao"), action, false, evidence).decision)
            assertEquals(ProposalFamilyDecision.ALLOWED, ProposalEligibility.check(hero("WJ10427", "Xiahou Mao"), hero("WJ10215", "Xiahou Ba"), action, false, evidence).decision)
            assertEquals(ProposalFamilyDecision.ALLOWED, ProposalEligibility.check(hero("WJ10215", "Xiahou Ba"), hero("WJ10427", "Xiahou Mao"), action, false, evidence).decision)
        }

        // Separate Cao and Xiahou trees: zero links between Cao and Xiahou
        assertTrue(evidence.explain("WJ10001", "WJ10034").supportedPaths.isEmpty())
        assertTrue(evidence.explain("WJ10104", "WJ10427").supportedPaths.isEmpty())

        // Pack isolation: valid Cao + invalid Xiahou enables only Cao; invalid Cao + valid Xiahou enables only Xiahou.
        val badXiahou = (CaoTestData.caoAnchorFamilies() + xiahouAnchorFamilies()).toMutableMap().apply {
            put(HeroId("WJ10427"), CaoTestData.emptySnap)
        }
        val onlyCao = VanillaCampaignVerifier.verifyAll(campaign, "S10102", 1, nativeEdges, scenarioProfile = verifiedCaoProfile(overrideAnchors = badXiahou))
        assertTrue(onlyCao.verified)
        assertTrue("cao-pei-v1" in onlyCao.catalogues.map { it.version })
        assertFalse("xiahou-qiao-v1" in onlyCao.catalogues.map { it.version })

        val badCao = (CaoTestData.caoAnchorFamilies() + xiahouAnchorFamilies()).toMutableMap().apply {
            put(HeroId("WJ10001"), CaoTestData.emptySnap)
        }
        val onlyXiahou = VanillaCampaignVerifier.verifyAll(campaign, "S10102", 1, nativeEdges, scenarioProfile = verifiedCaoProfile(overrideAnchors = badCao))
        assertTrue(onlyXiahou.verified)
        assertTrue("xiahou-qiao-v1" in onlyXiahou.catalogues.map { it.version })
        assertFalse("cao-pei-v1" in onlyXiahou.catalogues.map { it.version })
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
            assertEquals(ProposalFamilyDecision.ALLOWED, ProposalEligibility.check(hero("A", "A"), hero("B", "B"), action, false, maternalEvidence).decision)
            assertEquals(ProposalFamilyDecision.ALLOWED, ProposalEligibility.check(hero("B", "B"), hero("A", "A"), action, false, maternalEvidence).decision)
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
            assertEquals(ProposalFamilyDecision.DEFERRED_RELEVANT_DISPUTE, ProposalEligibility.check(hero("A", "A"), hero("B", "B"), action, false, disputedEvidence).decision)
            assertEquals(ProposalFamilyDecision.DEFERRED_RELEVANT_DISPUTE, ProposalEligibility.check(hero("B", "B"), hero("A", "A"), action, false, disputedEvidence).decision)
        }
    }
}
