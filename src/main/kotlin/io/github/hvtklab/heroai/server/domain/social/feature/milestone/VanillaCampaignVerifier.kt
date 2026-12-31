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

/** Result of Server-only vanilla identity verification for one campaign at a cutoff day. */
data class VanillaVerificationResult(
    val verified: Boolean,
    val reason: String,
    val catalogue: CuratedGenealogyCatalogue? = null,
) {
    val catalogueVersion: String?
        get() = catalogue?.version
}

/**
 * Verifies whether a loaded campaign matches an audited vanilla profile (D1 = A):
 * requires a verified Bridge [NativeScenarioProfileSnapshot] (profile ID, installed catalogue SHA-256 hashes,
 * and loaded runtime anchor records including deceased heroes outside the playable roster), plus a scenario ID
 * in the 23 vanilla scenarios and no contradicting native `SCENARIO` or `GI100715` clan evidence.
 *
 * Missing proof, legacy clients, modified catalogues, runtime overrides, or unknown scenarios keep curated
 * ancestry disabled for that campaign only. Verification is stateless per snapshot with zero carryover.
 */
object VanillaCampaignVerifier {
    const val VANILLA_PROFILE_ID = "vanilla-27142855"
    const val EXPECTED_HERO_SHA256 = "8037c8937945dcf0de1d7b3a133a2daeacf2b09a3c3ec44ab26df0810b8ce42d"
    const val EXPECTED_STORY_HERO_SHA256 = "8d2bc5bddb2df41b94ba49ef8b23106dd106926c7735883cb8bd5c97e60eb1c8"
    const val EXPECTED_GENTRY_SHA256 = "7b5713131586871a548e9fa1fc3b8bcc18bf5f3ae193349b9f89b6b3c5426b55"

    /** All 23 vanilla scenario IDs audited from `GameStoryHero.json` (each contains all 5 Cao anchors once). */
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

    fun verify(
        campaignKey: String,
        scenarioId: String,
        cutoffDay: Int,
        familyEdges: List<FamilyEvidenceEdgeEntity>,
        organizationEdges: List<OrganizationEvidenceEdgeEntity> = emptyList(),
        organizationCoverage: List<OrganizationEvidenceCoverageEntity> = emptyList(),
        catalogue: CuratedGenealogyCatalogue = CuratedGenealogyCatalogue.CAO_V1,
        scenarioProfile: NativeScenarioProfileSnapshot? = null,
    ): VanillaVerificationResult {
        if (scenarioId !in VERIFIED_VANILLA_SCENARIO_IDS) {
            return VanillaVerificationResult(
                verified = false,
                reason = "unsupported_scenario:$scenarioId",
            )
        }
        if (scenarioProfile == null) {
            return VanillaVerificationResult(
                verified = false,
                reason = "missing_scenario_profile",
            )
        }
        if (scenarioProfile.profileId != VANILLA_PROFILE_ID) {
            return VanillaVerificationResult(
                verified = false,
                reason = "unverified_profile:${scenarioProfile.profileId ?: "none"}",
            )
        }
        if (!scenarioProfile.heroCatalogueSha256.equals(EXPECTED_HERO_SHA256, ignoreCase = true) ||
            !scenarioProfile.storyHeroCatalogueSha256.equals(EXPECTED_STORY_HERO_SHA256, ignoreCase = true) ||
            !scenarioProfile.gentryCatalogueSha256.equals(EXPECTED_GENTRY_SHA256, ignoreCase = true)
        ) {
            return VanillaVerificationResult(
                verified = false,
                reason = "catalogue_hash_mismatch",
            )
        }
        val anchorFamilies = scenarioProfile.anchorFamilies
            ?: return VanillaVerificationResult(
                verified = false,
                reason = "missing_runtime_anchor_families",
            )

        val anchorIds = catalogue.anchorHeroIds
        val missingAnchors = anchorIds.filterNot { id -> anchorFamilies.keys.any { it.value == id } }
        if (missingAnchors.isNotEmpty()) {
            return VanillaVerificationResult(
                verified = false,
                reason = "missing_runtime_anchors:${missingAnchors.joinToString(",")}",
            )
        }

        // 1. Loaded runtime anchor snapshots must INDEPENDENTLY satisfy every required link and role (R2).
        // Stored DB SCENARIO rows are checked only for contradictions and never manufacture proof.
        val runtimeParentPairs = linkedSetOf<Pair<String, String>>() // child -> parent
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
                return VanillaVerificationResult(false, "incomplete_runtime_anchor:$owner")
            }
            for (f in fathers) {
                if (f.value == owner) return VanillaVerificationResult(false, "anchor_self_edge:$owner")
                runtimeParentPairs += owner to f.value
                runtimeFathersByChild.getOrPut(owner) { linkedSetOf() }.add(f.value)
            }
            for (m in mothers) {
                if (m.value == owner) return VanillaVerificationResult(false, "anchor_self_edge:$owner")
                runtimeParentPairs += owner to m.value
                runtimeMothersByChild.getOrPut(owner) { linkedSetOf() }.add(m.value)
            }
            for (c in children) {
                if (c.value == owner) return VanillaVerificationResult(false, "anchor_self_edge:$owner")
                runtimeParentPairs += c.value to owner
            }
            for (s in siblings.keys) {
                if (s.value == owner) return VanillaVerificationResult(false, "anchor_self_edge:$owner")
                runtimeSiblingPairs += setOf(owner, s.value)
            }
        }

        // Check required links strictly against LOADED runtime records (stored rows cannot fill gaps).
        val caoSong = CuratedGenealogyCatalogue.CAO_SONG_ID
        val caoCao = CuratedGenealogyCatalogue.CAO_CAO_ID
        val caoDe = CuratedGenealogyCatalogue.CAO_DE_ID
        val caoRen = CuratedGenealogyCatalogue.CAO_REN_ID
        val caoChun = CuratedGenealogyCatalogue.CAO_CHUN_ID

        if ((caoCao to caoSong) !in runtimeParentPairs) {
            return VanillaVerificationResult(false, "missing_runtime_anchor_link:cao_cao_father")
        }
        if ((caoDe to caoSong) !in runtimeParentPairs) {
            return VanillaVerificationResult(false, "missing_runtime_anchor_link:cao_de_father")
        }
        if (setOf(caoCao, caoDe) !in runtimeSiblingPairs) {
            return VanillaVerificationResult(false, "missing_runtime_anchor_link:cao_cao_cao_de_sibling")
        }
        if (setOf(caoRen, caoChun) !in runtimeSiblingPairs) {
            return VanillaVerificationResult(false, "missing_runtime_anchor_link:cao_ren_cao_chun_sibling")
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
                return VanillaVerificationResult(false, "anchor_self_edge:${edge.ownerId}")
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
                return VanillaVerificationResult(false, "anchor_dual_parent_role:$anchorId")
            }
        }

        // Reject contradicting fathers on the 5 Cao anchors (e.g., mod reusing IDs with altered lineage).
        if (fathersByChild[caoCao].orEmpty().any { it != caoSong }) {
            return VanillaVerificationResult(false, "contradicting_anchor_father:$caoCao")
        }
        if (fathersByChild[caoDe].orEmpty().any { it != caoSong }) {
            return VanillaVerificationResult(false, "contradicting_anchor_father:$caoDe")
        }
        for (noFatherAnchor in listOf(caoSong, caoRen, caoChun)) {
            if (fathersByChild[noFatherAnchor].orEmpty().isNotEmpty()) {
                return VanillaVerificationResult(false, "contradicting_anchor_father:$noFatherAnchor")
            }
        }

        // When scenario clan evidence for GI100715 is observed, verify all 5 Cao anchors belong to it.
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
                return VanillaVerificationResult(false, "clan_anchor_mismatch:${missing.joinToString(",")}")
            }
        }

        return VanillaVerificationResult(
            verified = true,
            reason = "verified:${catalogue.version}:$scenarioId",
            catalogue = catalogue,
        )
    }
}
