package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationScope
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceEdgeEntity

/** Typed failure classification so callers never parse diagnostic reason strings. */
enum class VanillaVerificationFailure {
    UNSUPPORTED_SCENARIO,
    MISSING_SCENARIO_PROFILE,
    UNVERIFIED_PROFILE,
    CATALOGUE_HASH_MISMATCH,
    MISSING_RUNTIME_ANCHOR_FAMILIES,
    MISSING_RUNTIME_ANCHORS,
    INCOMPLETE_RUNTIME_ANCHOR,
    CONFLICTING_RUNTIME_PROOF,
    ANCHOR_SELF_EDGE,
    MISSING_RUNTIME_ANCHOR_LINK,
    ANCHOR_DUAL_PARENT_ROLE,
    CONTRADICTING_ANCHOR_FATHER,
    CLAN_ANCHOR_MISMATCH,
    NO_CURATED_PACKS,
}

/** Result of Server-only vanilla identity verification for one campaign at a cutoff day. */
data class VanillaVerificationResult(
    val verified: Boolean,
    val reason: String,
    val catalogue: CuratedGenealogyCatalogue? = null,
    val catalogues: List<CuratedGenealogyCatalogue> = listOfNotNull(catalogue),
    val failure: VanillaVerificationFailure? = null,
) {
    val catalogueVersion: String?
        get() = if (catalogues.size <= 1) catalogue?.version else catalogues.joinToString(",") { it.version }
}

/**
 * Verifies whether a loaded campaign matches an audited vanilla profile (D1 = A):
 * requires a verified Bridge [NativeScenarioProfileSnapshot] (profile ID, installed catalogue SHA-256 hashes,
 * and loaded runtime anchor records including deceased heroes outside the playable roster), plus a scenario ID
 * in the 23 vanilla scenarios and no contradicting native `SCENARIO` or clan evidence for that pack.
 *
 * Missing proof, modified catalogues, runtime overrides, or unknown scenarios keep curated ancestry disabled
 * for the affected pack or campaign only. Verification is stateless per snapshot with zero carryover.
 */
object VanillaCampaignVerifier {
    const val VANILLA_PROFILE_ID = "vanilla-27142855"
    const val EXPECTED_HERO_SHA256 = "8037c8937945dcf0de1d7b3a133a2daeacf2b09a3c3ec44ab26df0810b8ce42d"
    const val EXPECTED_STORY_HERO_SHA256 = "8d2bc5bddb2df41b94ba49ef8b23106dd106926c7735883cb8bd5c97e60eb1c8"
    const val EXPECTED_GENTRY_SHA256 = "7b5713131586871a548e9fa1fc3b8bcc18bf5f3ae193349b9f89b6b3c5426b55"

    /** All 23 vanilla scenario IDs audited from `GameStoryHero.json`. */
    val VERIFIED_VANILLA_SCENARIO_IDS: Set<String> = linkedSetOf(
        "S10102",
        "S10108",
        "S10115",
        "S10202",
        "S10208",
        "S10215",
        "S10302",
        "S10315",
        "S10402",
        "S10415",
        "S10502",
        "S10515",
        "S10602",
        "S10615",
        "S10702",
        "S10715",
        "S10802",
        "S10815",
        "S10915",
        "S11015",
        "S11115",
        "S11215",
        "S11315",
    )

    /**
     * Verifies each current curated genealogy pack independently and merges only verified packs.
     * Each pack is checked once with no legacy fallback.
     */
    fun verifyAll(
        campaignKey: String,
        scenarioId: String,
        cutoffDay: Int,
        familyEdges: List<FamilyEvidenceEdgeEntity>,
        organizationEdges: List<OrganizationEvidenceEdgeEntity> = emptyList(),
        organizationCoverage: List<OrganizationEvidenceCoverageEntity> = emptyList(),
        scenarioProfile: NativeScenarioProfileSnapshot? = null,
        packs: List<CuratedGenealogyCatalogue> = CuratedGenealogyRegistry.ALL_PACKS,
    ): VanillaVerificationResult {
        val verifiedPacks = mutableListOf<CuratedGenealogyCatalogue>()
        var firstFailure: VanillaVerificationResult? = null
        for (pack in packs) {
            val res = verify(
                campaignKey = campaignKey,
                scenarioId = scenarioId,
                cutoffDay = cutoffDay,
                familyEdges = familyEdges,
                organizationEdges = organizationEdges,
                organizationCoverage = organizationCoverage,
                catalogue = pack,
                scenarioProfile = scenarioProfile,
            )
            if (res.verified && res.catalogue != null) {
                verifiedPacks += res.catalogue
            } else if (firstFailure == null) {
                firstFailure = res
            }
        }
        return if (verifiedPacks.isNotEmpty()) {
            VanillaVerificationResult(
                verified = true,
                reason = "verified:${verifiedPacks.joinToString(",") { it.version }}:$scenarioId",
                catalogue = verifiedPacks.first(),
                catalogues = verifiedPacks,
            )
        } else {
            firstFailure ?: VanillaVerificationResult(
                verified = false,
                reason = "no_curated_packs",
                failure = VanillaVerificationFailure.NO_CURATED_PACKS,
            )
        }
    }

    fun verify(
        campaignKey: String,
        scenarioId: String,
        cutoffDay: Int,
        familyEdges: List<FamilyEvidenceEdgeEntity>,
        organizationEdges: List<OrganizationEvidenceEdgeEntity> = emptyList(),
        organizationCoverage: List<OrganizationEvidenceCoverageEntity> = emptyList(),
        catalogue: CuratedGenealogyCatalogue,
        scenarioProfile: NativeScenarioProfileSnapshot? = null,
    ): VanillaVerificationResult {
        if (scenarioId !in VERIFIED_VANILLA_SCENARIO_IDS) {
            return VanillaVerificationResult(
                verified = false,
                reason = "unsupported_scenario:$scenarioId",
                failure = VanillaVerificationFailure.UNSUPPORTED_SCENARIO,
            )
        }
        if (scenarioProfile == null) {
            return VanillaVerificationResult(
                verified = false,
                reason = "missing_scenario_profile",
                failure = VanillaVerificationFailure.MISSING_SCENARIO_PROFILE,
            )
        }
        if (scenarioProfile.profileId != VANILLA_PROFILE_ID) {
            return VanillaVerificationResult(
                verified = false,
                reason = "unverified_profile:${scenarioProfile.profileId ?: "none"}",
                failure = VanillaVerificationFailure.UNVERIFIED_PROFILE,
            )
        }
        if (!scenarioProfile.heroCatalogueSha256.equals(EXPECTED_HERO_SHA256, ignoreCase = true) ||
            !scenarioProfile.storyHeroCatalogueSha256.equals(EXPECTED_STORY_HERO_SHA256, ignoreCase = true) ||
            !scenarioProfile.gentryCatalogueSha256.equals(EXPECTED_GENTRY_SHA256, ignoreCase = true)
        ) {
            return VanillaVerificationResult(
                verified = false,
                reason = "catalogue_hash_mismatch",
                failure = VanillaVerificationFailure.CATALOGUE_HASH_MISMATCH,
            )
        }
        val anchorFamilies = scenarioProfile.anchorFamilies
            ?: return VanillaVerificationResult(
                verified = false,
                reason = "missing_runtime_anchor_families",
                failure = VanillaVerificationFailure.MISSING_RUNTIME_ANCHOR_FAMILIES,
            )

        val anchorIds = catalogue.anchorHeroIds
        val missingAnchors = anchorIds.filterNot { id -> anchorFamilies.keys.any { it.value == id } }
        if (missingAnchors.isNotEmpty()) {
            return VanillaVerificationResult(
                verified = false,
                reason = "missing_runtime_anchors:${missingAnchors.joinToString(",")}",
                failure = VanillaVerificationFailure.MISSING_RUNTIME_ANCHORS,
            )
        }

        // 1. Loaded runtime anchor snapshots must INDEPENDENTLY satisfy every required link and role.
        // Stored DB SCENARIO rows are checked only for contradictions and never manufacture proof.
        val runtimeFathersByChild = linkedMapOf<String, MutableSet<String>>()
        val runtimeMothersByChild = linkedMapOf<String, MutableSet<String>>()
        val runtimeSiblingPairs = linkedSetOf<Set<String>>()

        for ((heroId, snap) in anchorFamilies) {
            val owner = heroId.value
            if (owner !in anchorIds) continue
            val fathers = snap.fathers
            val mothers = snap.mothers
            val children = snap.children
            val siblings = snap.siblings
            if (fathers == null || mothers == null || children == null || siblings == null) {
                return VanillaVerificationResult(
                    verified = false,
                    reason = "incomplete_runtime_anchor:$owner",
                    failure = VanillaVerificationFailure.INCOMPLETE_RUNTIME_ANCHOR,
                )
            }
            for (f in fathers) {
                if (f.value == owner) {
                    return VanillaVerificationResult(false, "anchor_self_edge:$owner", failure = VanillaVerificationFailure.ANCHOR_SELF_EDGE)
                }
                runtimeFathersByChild.getOrPut(owner) { linkedSetOf() }.add(f.value)
            }
            for (m in mothers) {
                if (m.value == owner) {
                    return VanillaVerificationResult(false, "anchor_self_edge:$owner", failure = VanillaVerificationFailure.ANCHOR_SELF_EDGE)
                }
                runtimeMothersByChild.getOrPut(owner) { linkedSetOf() }.add(m.value)
            }
            for (c in children) {
                if (c.value == owner) {
                    return VanillaVerificationResult(false, "anchor_self_edge:$owner", failure = VanillaVerificationFailure.ANCHOR_SELF_EDGE)
                }
            }
            for (s in siblings.keys) {
                if (s.value == owner) {
                    return VanillaVerificationResult(false, "anchor_self_edge:$owner", failure = VanillaVerificationFailure.ANCHOR_SELF_EDGE)
                }
                runtimeSiblingPairs += setOf(owner, s.value)
            }
        }

        // Check required links strictly against LOADED runtime records (stored rows cannot fill gaps).
        for ((child, expectedFather) in catalogue.requiredFatherLinks) {
            if (runtimeFathersByChild[child] != setOf(expectedFather)) {
                return VanillaVerificationResult(
                    false,
                    "missing_runtime_anchor_link:${child}_father",
                    failure = VanillaVerificationFailure.MISSING_RUNTIME_ANCHOR_LINK,
                )
            }
        }
        for ((sibA, sibB) in catalogue.requiredSiblingPairs) {
            if (setOf(sibA, sibB) !in runtimeSiblingPairs) {
                return VanillaVerificationResult(
                    false,
                    "missing_runtime_anchor_link:${sibA}_${sibB}_sibling",
                    failure = VanillaVerificationFailure.MISSING_RUNTIME_ANCHOR_LINK,
                )
            }
        }

        // 2. Check contradictions across BOTH loaded runtime anchors and persisted SCENARIO edges.
        val fathersByChild = linkedMapOf<String, MutableSet<String>>()
        val mothersByChild = linkedMapOf<String, MutableSet<String>>()
        runtimeFathersByChild.forEach { (k, v) -> fathersByChild.getOrPut(k) { linkedSetOf() }.addAll(v) }
        runtimeMothersByChild.forEach { (k, v) -> mothersByChild.getOrPut(k) { linkedSetOf() }.addAll(v) }

        val scenarioEdges = familyEdges.asSequence()
            .filter {
                it.campaignKey == campaignKey &&
                    !it.isReverted &&
                    it.source == FamilyEvidenceSource.SCENARIO &&
                    it.observedDay <= cutoffDay &&
                    (it.endedDay == null || it.endedDay > cutoffDay)
            }
            .toList()

        for (edge in scenarioEdges) {
            if (edge.ownerId in anchorIds && edge.ownerId == edge.targetId) {
                return VanillaVerificationResult(
                    false,
                    "anchor_self_edge:${edge.ownerId}",
                    failure = VanillaVerificationFailure.ANCHOR_SELF_EDGE,
                )
            }
            when (edge.role) {
                FamilyEdgeRole.FATHER ->
                    fathersByChild.getOrPut(edge.ownerId) { linkedSetOf() }.add(edge.targetId)
                FamilyEdgeRole.MOTHER ->
                    mothersByChild.getOrPut(edge.ownerId) { linkedSetOf() }.add(edge.targetId)
                else -> Unit
            }
        }

        for (anchorId in anchorIds) {
            val dual = fathersByChild[anchorId].orEmpty() intersect mothersByChild[anchorId].orEmpty()
            if (dual.isNotEmpty()) {
                return VanillaVerificationResult(
                    false,
                    "anchor_dual_parent_role:$anchorId",
                    failure = VanillaVerificationFailure.ANCHOR_DUAL_PARENT_ROLE,
                )
            }
        }

        // Reject contradicting fathers on pack anchors (e.g., mod reusing IDs with altered lineage).
        for ((child, expectedFather) in catalogue.requiredFatherLinks) {
            if (fathersByChild[child].orEmpty().any { it != expectedFather }) {
                return VanillaVerificationResult(
                    false,
                    "contradicting_anchor_father:$child",
                    failure = VanillaVerificationFailure.CONTRADICTING_ANCHOR_FATHER,
                )
            }
        }
        for (noFatherAnchor in catalogue.noFatherAnchors) {
            if (fathersByChild[noFatherAnchor].orEmpty().isNotEmpty()) {
                return VanillaVerificationResult(
                    false,
                    "contradicting_anchor_father:$noFatherAnchor",
                    failure = VanillaVerificationFailure.CONTRADICTING_ANCHOR_FATHER,
                )
            }
        }

        // When scenario clan evidence for this pack's clan is observed, verify all pack anchors belong to it.
        val clanId = catalogue.clanId
        val activeClanEdges = organizationEdges.filter {
            it.campaignKey == campaignKey &&
                !it.isReverted &&
                it.organizationScope == OrganizationScope.CLAN &&
                it.organizationId == clanId &&
                it.source == OrganizationEvidenceSource.SCENARIO &&
                it.observedDay <= cutoffDay &&
                (it.endedDay == null || it.endedDay > cutoffDay)
        }
        val latestClanMemberCoverage = organizationCoverage.asSequence()
            .filter {
                it.campaignKey == campaignKey &&
                    !it.isReverted &&
                    it.organizationScope == OrganizationScope.CLAN &&
                    it.organizationId == clanId &&
                    it.source == OrganizationEvidenceSource.SCENARIO &&
                    it.slot == OrganizationEvidenceSlot.CLAN_MEMBERS &&
                    it.observedDay <= cutoffDay
            }
            .maxWithOrNull(compareBy({ it.observedDay }, { it.id }))

        val clanObserved = activeClanEdges.isNotEmpty() ||
            latestClanMemberCoverage?.status == OrganizationCoverageStatus.PRESENT ||
            latestClanMemberCoverage?.status == OrganizationCoverageStatus.EMPTY
        if (clanObserved) {
            val clanMembers = activeClanEdges
                .filter { it.role == OrganizationEdgeRole.CLAN_MEMBER }
                .mapTo(hashSetOf()) { it.heroId }
            val missing = anchorIds.filterNot { it in clanMembers }
            if (missing.isNotEmpty()) {
                return VanillaVerificationResult(
                    false,
                    "clan_anchor_mismatch:${missing.joinToString(",")}",
                    failure = VanillaVerificationFailure.CLAN_ANCHOR_MISMATCH,
                )
            }
        }

        return VanillaVerificationResult(
            verified = true,
            reason = "verified:${catalogue.version}:$scenarioId",
            catalogue = catalogue,
        )
    }
}
