package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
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
 * Verifies whether a campaign matches the expected vanilla scenario ID and Cao native `SCENARIO` anchors
 * using only data Bridge already sends — no extra wire payload, Bridge change, or DB migration.
 *
 * Any mismatch, contradiction, unknown scenario, or missing anchor keeps curated ancestry disabled for that
 * campaign only. Verification is stateless per campaign snapshot so one verified session never enables another.
 */
object VanillaCampaignVerifier {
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
    ): VanillaVerificationResult {
        if (scenarioId !in VERIFIED_VANILLA_SCENARIO_IDS) {
            return VanillaVerificationResult(
                verified = false,
                reason = "unsupported_scenario:$scenarioId",
            )
        }

        val scenarioEdges = familyEdges.asSequence()
            .filter {
                it.campaignKey == campaignKey &&
                    !it.isReverted &&
                    it.source == FamilyEvidenceSource.SCENARIO &&
                    it.observedDay <= cutoffDay &&
                    (it.endedDay == null || it.endedDay > cutoffDay)
            }
            .toList()

        if (scenarioEdges.isEmpty()) {
            return VanillaVerificationResult(
                verified = false,
                reason = "missing_scenario_family_anchors",
            )
        }

        val anchorIds = catalogue.anchorHeroIds
        val parentPairs = linkedSetOf<Pair<String, String>>() // child -> parent
        val fathersByChild = linkedMapOf<String, MutableSet<String>>()
        val mothersByChild = linkedMapOf<String, MutableSet<String>>()
        val siblingPairs = linkedSetOf<Set<String>>()

        for (edge in scenarioEdges) {
            if (edge.ownerId in anchorIds && edge.ownerId == edge.targetId) {
                return VanillaVerificationResult(false, "anchor_self_edge:${edge.ownerId}")
            }
            when (edge.role) {
                FamilyEdgeRole.FATHER -> {
                    parentPairs += edge.ownerId to edge.targetId
                    fathersByChild.getOrPut(edge.ownerId) { linkedSetOf() }.add(edge.targetId)
                }
                FamilyEdgeRole.MOTHER -> {
                    parentPairs += edge.ownerId to edge.targetId
                    mothersByChild.getOrPut(edge.ownerId) { linkedSetOf() }.add(edge.targetId)
                }
                FamilyEdgeRole.CHILD -> {
                    parentPairs += edge.targetId to edge.ownerId
                }
                FamilyEdgeRole.BROTHER,
                FamilyEdgeRole.SISTER,
                FamilyEdgeRole.SIBLING,
                -> {
                    siblingPairs += setOf(edge.ownerId, edge.targetId)
                }
                FamilyEdgeRole.UNKNOWN -> Unit
            }
        }

        for (anchorId in anchorIds) {
            val dual = fathersByChild[anchorId].orEmpty() intersect mothersByChild[anchorId].orEmpty()
            if (dual.isNotEmpty()) {
                return VanillaVerificationResult(false, "anchor_dual_parent_role:$anchorId")
            }
        }

        // Required native SCENARIO links for vanilla Cao anchors:
        // Cao Song -> Cao Cao, Cao Song -> Cao De, Cao Cao <-> Cao De, Cao Ren <-> Cao Chun.
        val caoSong = CuratedGenealogyCatalogue.CAO_SONG_ID
        val caoCao = CuratedGenealogyCatalogue.CAO_CAO_ID
        val caoDe = CuratedGenealogyCatalogue.CAO_DE_ID
        val caoRen = CuratedGenealogyCatalogue.CAO_REN_ID
        val caoChun = CuratedGenealogyCatalogue.CAO_CHUN_ID

        if ((caoCao to caoSong) !in parentPairs) {
            return VanillaVerificationResult(false, "missing_anchor_link:cao_cao_father")
        }
        if ((caoDe to caoSong) !in parentPairs) {
            return VanillaVerificationResult(false, "missing_anchor_link:cao_de_father")
        }
        if (setOf(caoCao, caoDe) !in siblingPairs) {
            return VanillaVerificationResult(false, "missing_anchor_link:cao_cao_cao_de_sibling")
        }
        if (setOf(caoRen, caoChun) !in siblingPairs) {
            return VanillaVerificationResult(false, "missing_anchor_link:cao_ren_cao_chun_sibling")
        }

        // Reject contradicting SCENARIO fathers on the 5 Cao anchors (e.g., mod reusing IDs with altered lineage).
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
