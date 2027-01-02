package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.id.ClanId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.social.lookup.LookupCoverageNotice
import io.github.hvtklab.heroai.contract.social.lookup.LookupFactCategory
import io.github.hvtklab.heroai.contract.social.lookup.LookupFactCode
import io.github.hvtklab.heroai.contract.social.lookup.LookupFactDto
import io.github.hvtklab.heroai.contract.social.lookup.LookupFactStatus
import io.github.hvtklab.heroai.contract.social.lookup.LookupFilter
import io.github.hvtklab.heroai.contract.social.lookup.LookupLineage
import io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus
import io.github.hvtklab.heroai.contract.social.lookup.LookupSiblingCertainty
import io.github.hvtklab.heroai.contract.social.lookup.SocialLookupDto
import io.github.hvtklab.heroai.contract.social.lookup.SocialLookupRowDto
import io.github.hvtklab.heroai.contract.social.lookup.SocialLookupScoreDto
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CuratedGenealogyCatalogue
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.model.DatedOrganizationAffiliation
import io.github.hvtklab.heroai.server.domain.social.model.FamilyCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipKind
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipPath
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.KinshipLineage
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationScope
import io.github.hvtklab.heroai.server.domain.social.model.ParentalRole
import io.github.hvtklab.heroai.server.domain.social.model.SiblingCertainty
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceCoverageEntity
import kotlin.math.abs

internal data class HeroDirectoryEntry(
    val heroId: String,
    val name: String,
    val status: LookupPartnerStatus,
)

/**
 * Pure, single-snapshot projector for [SocialLookupDto].
 *
 * Orients every fact from `selectedHeroId` toward each partner, enforces `viewerHeroId`'s
 * information boundaries (never exposing private NPC households, quarantined claims, or
 * anonymous `placeholder:*` curated nodes), and uses a bounded five-hop family neighborhood
 * instead of scanning whole-campaign pairs.
 */
internal object SocialLookupProjector {
    /**
     * Single Lookup visibility gate (M2 Hero Lifecycle D9–D15): only confirmed `ACTIVE` (ALIVE)
     * and `DECEASED` heroes appear in Lookup rows, counts, filters, Details, and direct queries.
     * `NOT_IN_PLAY` / absent (`UNKNOWN`) heroes stay in the internal graph for kinship/eligibility
     * but are never exposed in Lookup.
     */
    internal fun isLookupVisibleStatus(status: LookupPartnerStatus?): Boolean =
        status == LookupPartnerStatus.ACTIVE || status == LookupPartnerStatus.DECEASED

    /**
     * Only confirmed living (`ACTIVE`) heroes may be newly marked as a player Crush (M2 L-R1).
     * `DECEASED`, `NOT_IN_PLAY`, and absent (`UNKNOWN`) heroes can never receive a new Crush mark.
     */
    internal fun isCrushMarkableStatus(status: LookupPartnerStatus?): Boolean =
        status == LookupPartnerStatus.ACTIVE

    /** Projects directed `fromHeroId -> toHeroId` family facts using Lookup vocabulary (for Overview DTOs). */
    fun projectFamilyFacts(
        fromHeroId: String,
        toHeroId: String,
        preparedFamily: PreparedFamilyEvidence?,
        familyCoverage: List<FamilyEvidenceCoverageEntity>,
    ): List<LookupFactDto> {
        if (preparedFamily == null || fromHeroId == toHeroId) return emptyList()
        val explanation = preparedFamily.explain(fromHeroId, toHeroId)
        val familyCoverageBySlot = hashMapOf<FamilyCoverageKey, FamilyCoverageStatus>()
        for (cov in familyCoverage) {
            familyCoverageBySlot[FamilyCoverageKey(cov.ownerId, cov.source, cov.slot)] = cov.status
        }
        return orderFacts(
            buildFamilyFacts(
                explanation = explanation,
                familyCoverageBySlot = familyCoverageBySlot,
            ).facts,
        )
    }

    fun project(
        selectedHeroId: String,
        viewerHeroId: String,
        world: SnapshotWorldContext,
    ): SocialLookupDto {
        val identities = world.identities
        val canonicalSelectedId = identities.canonicalId(selectedHeroId)
        val canonicalViewerId = identities.canonicalId(viewerHeroId)
        val selected = HeroId(canonicalSelectedId)
        val preparedFamily = world.evidence.family
        val familyCoverage = world.evidence.familyCoverage
        val organizations = world.evidence.organizations

        // Index organization affiliations and latest coverage once.
        val orgCoverage = hashMapOf<OrgCoverageKey, OrganizationCoverageStatus>()
        if (organizations != null) {
            for (cov in organizations.coverage) {
                orgCoverage[OrgCoverageKey(cov.organizationScope, cov.organizationId, cov.source, cov.slot)] = cov.status
            }
        }

        val liveClanMembers = linkedMapOf<String, MutableMap<String, MutableSet<OrganizationEdgeRole>>>()
        val scenarioClanMembers = linkedMapOf<String, MutableMap<String, MutableSet<OrganizationEdgeRole>>>()
        val liveClansByHero = linkedMapOf<String, MutableSet<String>>()
        val scenarioClansByHero = linkedMapOf<String, MutableSet<String>>()
        val playerHouseholdRetainers = linkedSetOf<String>()
        val playerHouseholdBorrowed = linkedSetOf<String>()

        val viewerHouseholdOrgId = playerHouseholdOrgId(canonicalViewerId)
        if (organizations != null) {
            for (aff in organizations.affiliations) {
                val memberId = identities.canonicalId(aff.heroId)
                when (aff.organizationScope) {
                    OrganizationScope.CLAN -> {
                        when (aff.source) {
                            OrganizationEvidenceSource.LIVE -> {
                                liveClanMembers
                                    .getOrPut(aff.organizationId) { linkedMapOf() }
                                    .getOrPut(memberId) { linkedSetOf() }
                                    .add(aff.role)
                                liveClansByHero.getOrPut(memberId) { linkedSetOf() }.add(aff.organizationId)
                            }
                            OrganizationEvidenceSource.SCENARIO -> {
                                scenarioClanMembers
                                    .getOrPut(aff.organizationId) { linkedMapOf() }
                                    .getOrPut(memberId) { linkedSetOf() }
                                    .add(aff.role)
                                scenarioClansByHero.getOrPut(memberId) { linkedSetOf() }.add(aff.organizationId)
                            }
                        }
                    }
                    OrganizationScope.PLAYER_HOUSEHOLD -> {
                        // D2: Only the active player's household is visible; never leak private NPC households.
                        if (aff.organizationId == viewerHouseholdOrgId && aff.source == OrganizationEvidenceSource.LIVE) {
                            when (aff.role) {
                                OrganizationEdgeRole.HOUSEHOLD_RETAINER -> playerHouseholdRetainers += memberId
                                OrganizationEdgeRole.BORROWED_RETAINER -> playerHouseholdBorrowed += memberId
                                else -> Unit
                            }
                        }
                    }
                }
            }
        }

        val allPlayerRetainers = playerHouseholdRetainers + playerHouseholdBorrowed
        val householdRetainersUnavailable =
            orgCoverage[OrgCoverageKey(
                OrganizationScope.PLAYER_HOUSEHOLD,
                viewerHouseholdOrgId,
                OrganizationEvidenceSource.LIVE,
                OrganizationEvidenceSlot.HOUSEHOLD_RETAINERS,
            )] == OrganizationCoverageStatus.UNAVAILABLE
        val householdBorrowedUnavailable =
            orgCoverage[OrgCoverageKey(
                OrganizationScope.PLAYER_HOUSEHOLD,
                viewerHouseholdOrgId,
                OrganizationEvidenceSource.LIVE,
                OrganizationEvidenceSlot.BORROWED_RETAINERS,
            )] == OrganizationCoverageStatus.UNAVAILABLE

        // Build bounded candidate set (no whole-campaign pair scans).
        val candidates = linkedSetOf<String>()
        candidates += world.storedPartners(selected)
        if (preparedFamily != null) {
            candidates += preparedFamily.graph.cleanNeighborhood(canonicalSelectedId, maxHops = 5)
        }
        // Live clan peers (scenario-only clan peers are never row-creating per D4).
        for (clanId in liveClansByHero[canonicalSelectedId].orEmpty()) {
            candidates += liveClanMembers[clanId]?.keys.orEmpty()
        }
        // Player household peers visible to viewerHeroId.
        // F1: Only confirmed regular HOUSEHOLD_RETAINERS establish NPC-to-NPC fellow-retainer co-service;
        // stale BORROWED_RETAINERS still connect directly to viewerHeroId but never fabricate NPC co-service.
        if (canonicalSelectedId == canonicalViewerId) {
            candidates += allPlayerRetainers
        } else {
            if (canonicalSelectedId in allPlayerRetainers) {
                candidates += canonicalViewerId
            }
            if (canonicalSelectedId in playerHouseholdRetainers) {
                candidates += playerHouseholdRetainers
            }
        }
        val normalizedCandidates = candidates.mapTo(linkedSetOf()) { identities.canonicalId(it) }
        normalizedCandidates.remove(canonicalSelectedId)

        val notices = linkedSetOf<LookupCoverageNotice>()
        val selectedLiveClans = liveClansByHero[canonicalSelectedId].orEmpty()
        val selectedScenarioClans = scenarioClansByHero[canonicalSelectedId].orEmpty()
        val selectedAllClans = selectedLiveClans + selectedScenarioClans

        // F2: Index family coverage once by (canonicalOwnerId, source, slot) at cutoffDay;
        // fresh runtime coverage takes precedence over stale/unavailable historical coverage.
        val familyCoverageBySlot = hashMapOf<FamilyCoverageKey, FamilyCoverageStatus>()
        for (cov in familyCoverage) {
            val ownerId = identities.canonicalId(cov.ownerId)
            val key = FamilyCoverageKey(ownerId, cov.source, cov.slot)
            val existing = familyCoverageBySlot[key]
            if (existing == null || (existing == FamilyCoverageStatus.UNAVAILABLE && cov.status != FamilyCoverageStatus.UNAVAILABLE)) {
                familyCoverageBySlot[key] = cov.status
            }
        }

        // Family coverage notice if selected officer has an unavailable family slot.
        if (familyCoverageBySlot.any { (k, status) -> k.ownerId == canonicalSelectedId && status == FamilyCoverageStatus.UNAVAILABLE }) {
            notices += LookupCoverageNotice.FAMILY_INCOMPLETE
        }
        // Household coverage notice if selected officer participates in player's household and a live read failed.
        if ((canonicalSelectedId == canonicalViewerId || canonicalSelectedId in allPlayerRetainers) &&
            (householdRetainersUnavailable || householdBorrowedUnavailable)
        ) {
            notices += LookupCoverageNotice.HOUSEHOLD_INCOMPLETE
        }
        // Clan coverage notice if any live clan of selectedHeroId has an unavailable head/members read.
        for (clanId in selectedLiveClans) {
            if (isClanIncomplete(orgCoverage, clanId)) {
                notices += LookupCoverageNotice.CLAN_INCOMPLETE
            }
        }

        val rowsWithSort = mutableListOf<RowWithSort>()

        for (partnerId in normalizedCandidates) {
            if (CuratedGenealogyCatalogue.isPlaceholderId(partnerId)) continue
            val partner = HeroId(partnerId)
            val dirEntry = world.directory[partnerId]
            if (!isLookupVisibleStatus(dirEntry?.status)) continue
            val relationship = world.relationship(selected, partner)

            val rowFacts = mutableListOf<LookupFactDto>()
            val detailsOnlyFacts = mutableListOf<LookupFactDto>()
            val filters = linkedSetOf<LookupFilter>()

            // 1. Active canonical social bonds.
            for (bond in relationship.activeBonds) {
                rowFacts += LookupFactDto(
                    category = LookupFactCategory.BOND,
                    code = bond.toFactCode(),
                    status = LookupFactStatus.ACTIVE,
                )
                filters += LookupFilter.BONDS
            }

            // 2. Family kinship paths (strictly from directed family evidence + verified curated packs; no legacy blood fallback).
            val familyOutcome = buildFamilyFacts(
                explanation = relationship.family,
                familyCoverageBySlot = familyCoverageBySlot,
            )
            if (familyOutcome.facts.isNotEmpty()) {
                rowFacts += familyOutcome.facts
                filters += LookupFilter.FAMILY
            }
            if (familyOutcome.incomplete) {
                notices += LookupCoverageNotice.FAMILY_INCOMPLETE
            }

            // 3. Score & hostility (keeping capAtBestFriend rule intact).
            val scoreDto = relationship.score?.let {
                SocialLookupScoreDto(metrics = it.metrics, relationStage = it.stage, relationLevel = it.level)
            }

            val isHostile = scoreDto?.relationLevel?.isHostile() == true
            if (isHostile) {
                rowFacts += LookupFactDto(
                    category = LookupFactCategory.HOSTILE,
                    code = LookupFactCode.HOSTILE,
                    status = LookupFactStatus.ACTIVE,
                )
                filters += LookupFilter.HOSTILE
            }

            // 4. Player household service (strictly scoped to viewerHeroId's household).
            val householdFact = buildHouseholdFact(
                selectedHeroId = canonicalSelectedId,
                partnerId = partnerId,
                viewerHeroId = canonicalViewerId,
                regularRetainers = playerHouseholdRetainers,
                borrowedRetainers = playerHouseholdBorrowed,
                retainersUnavailable = householdRetainersUnavailable,
                borrowedUnavailable = householdBorrowedUnavailable,
            )
            if (householdFact != null) {
                rowFacts += householdFact
                filters += LookupFilter.HOUSEHOLD
                if (householdFact.status == LookupFactStatus.LAST_KNOWN) {
                    notices += LookupCoverageNotice.HOUSEHOLD_INCOMPLETE
                }
            }

            // 5. Shared live clans (matched strictly by ClanId).
            val partnerLiveClans = liveClansByHero[partnerId].orEmpty()
            val sharedLiveClans = if (selectedLiveClans.isEmpty() || partnerLiveClans.isEmpty()) {
                emptyList()
            } else {
                selectedLiveClans.filter { it in partnerLiveClans }.sorted()
            }
            for (clanId in sharedLiveClans) {
                val rolesSelected = liveClanMembers[clanId]?.get(canonicalSelectedId).orEmpty()
                val rolesPartner = liveClanMembers[clanId]?.get(partnerId).orEmpty()
                val headUnavailable = isSlotUnavailable(orgCoverage, OrganizationScope.CLAN, clanId, OrganizationEvidenceSlot.CLAN_HEAD)
                val membersUnavailable = isSlotUnavailable(orgCoverage, OrganizationScope.CLAN, clanId, OrganizationEvidenceSlot.CLAN_MEMBERS)
                val code = when {
                    OrganizationEdgeRole.CLAN_HEAD in rolesPartner -> LookupFactCode.CLAN_HEAD
                    OrganizationEdgeRole.CLAN_HEAD in rolesSelected -> LookupFactCode.CLAN_MEMBER
                    else -> LookupFactCode.CLANMATE
                }
                val isLastKnown = when (code) {
                    LookupFactCode.CLAN_HEAD, LookupFactCode.CLAN_MEMBER -> headUnavailable || membersUnavailable
                    else -> membersUnavailable
                }
                if (isLastKnown) notices += LookupCoverageNotice.CLAN_INCOMPLETE
                rowFacts += LookupFactDto(
                    category = LookupFactCategory.CLAN,
                    code = code,
                    source = FamilyEvidenceSource.LIVE,
                    status = if (isLastKnown) LookupFactStatus.LAST_KNOWN else LookupFactStatus.ACTIVE,
                    clanId = ClanId(clanId),
                )
                filters += LookupFilter.CLAN
            }

            // Check whether this partner qualifies for a row at all.
            val hasNonNeutralScore = scoreDto != null && scoreDto.relationLevel != RelationLevel.UNACQUAINTED
            if (rowFacts.isEmpty() && !hasNonNeutralScore) {
                continue
            }

            // 6. Details-only clan notes on already-visible connections (D4 + borrowed retainer walkthrough).
            val partnerScenarioClans = scenarioClansByHero[partnerId].orEmpty()
            val sharedScenarioOnlyClans = if (selectedScenarioClans.isEmpty() || partnerScenarioClans.isEmpty()) {
                emptyList()
            } else {
                selectedScenarioClans.filter { it in partnerScenarioClans && it !in sharedLiveClans }.sorted()
            }
            for (clanId in sharedScenarioOnlyClans) {
                detailsOnlyFacts += LookupFactDto(
                    category = LookupFactCategory.CLAN,
                    code = LookupFactCode.CLANMATE,
                    source = FamilyEvidenceSource.SCENARIO,
                    status = LookupFactStatus.AT_SCENARIO_START,
                    clanId = ClanId(clanId),
                )
            }

            // Partner's separately supported clan membership (when not shared with selectedHeroId).
            for (clanId in partnerLiveClans.filterNot { it in selectedAllClans }.sorted()) {
                val incomplete = isClanIncomplete(orgCoverage, clanId)
                if (incomplete) notices += LookupCoverageNotice.CLAN_INCOMPLETE
                detailsOnlyFacts += LookupFactDto(
                    category = LookupFactCategory.CLAN,
                    code = LookupFactCode.CLAN_AFFILIATION,
                    source = FamilyEvidenceSource.LIVE,
                    status = if (incomplete) LookupFactStatus.LAST_KNOWN else LookupFactStatus.ACTIVE,
                    clanId = ClanId(clanId),
                )
            }
            for (clanId in partnerScenarioClans.filterNot { it in selectedAllClans || it in partnerLiveClans }.sorted()) {
                detailsOnlyFacts += LookupFactDto(
                    category = LookupFactCategory.CLAN,
                    code = LookupFactCode.CLAN_AFFILIATION,
                    source = FamilyEvidenceSource.SCENARIO,
                    status = LookupFactStatus.AT_SCENARIO_START,
                    clanId = ClanId(clanId),
                )
            }

            val allFacts = orderFacts(rowFacts) + detailsOnlyFacts
            val partnerName = dirEntry?.name?.takeIf { it.isNotBlank() } ?: partnerId
            val partnerStatus = dirEntry?.status ?: LookupPartnerStatus.NOT_IN_PLAY

            val isSevereHostile = scoreDto != null && scoreDto.metrics.total <= FriendshipStages.GRUDGE_THRESHOLD
            val hasMajorBond = LookupFilter.BONDS in filters
            val hasStructuralTie = LookupFilter.FAMILY in filters ||
                LookupFilter.HOUSEHOLD in filters ||
                LookupFilter.CLAN in filters

            val tier = when {
                hasMajorBond || isSevereHostile -> 0
                hasStructuralTie -> 1
                else -> 2
            }
            val scoreMagnitude = scoreDto?.metrics?.total?.let { abs(it) } ?: -1

            rowsWithSort += RowWithSort(
                tier = tier,
                scoreMagnitude = scoreMagnitude,
                partnerId = partnerId,
                row = SocialLookupRowDto(
                    partner = HeroRef(HeroId(partnerId), partnerName),
                    partnerStatus = partnerStatus,
                    score = scoreDto,
                    filters = filters,
                    facts = allFacts,
                ),
            )
        }

        val orderedRows = rowsWithSort
            .sortedWith(
                compareBy<RowWithSort> { it.tier }
                    .thenByDescending { it.scoreMagnitude }
                    .thenBy { it.partnerId },
            )
            .map { it.row }

        return SocialLookupDto(
            selectedHeroId = HeroId(canonicalSelectedId),
            viewerHeroId = HeroId(canonicalViewerId),
            rows = orderedRows,
            coverageNotices = notices.toList(),
        )
    }

    private data class OrgCoverageKey(
        val scope: OrganizationScope,
        val organizationId: String,
        val source: OrganizationEvidenceSource,
        val slot: OrganizationEvidenceSlot,
    )

    private data class RowWithSort(
        val tier: Int,
        val scoreMagnitude: Int,
        val partnerId: String,
        val row: SocialLookupRowDto,
    )

    private data class FamilyFactKey(
        val code: LookupFactCode,
        val lineage: LookupLineage?,
        val siblingCertainty: LookupSiblingCertainty?,
    )

    private data class FamilyCoverageKey(
        val ownerId: String,
        val source: FamilyEvidenceSource,
        val slot: io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot,
    )

    private data class FamilyFactsOutcome(
        val facts: List<LookupFactDto>,
        val incomplete: Boolean,
    )

    private data class EvaluatedPath(
        val code: LookupFactCode,
        val lineage: LookupLineage?,
        val status: LookupFactStatus,
        val source: FamilyEvidenceSource,
        val explicitForwardSiblingCode: LookupFactCode?,
        val hasAnyForwardSiblingEdge: Boolean,
        val siblingRoleDegraded: Boolean,
        val freshCertainty: LookupSiblingCertainty?,
        val certaintyDegradedByStale: Boolean,
        val roleOrLineageDegradedByStale: Boolean,
    )

    private fun isEvidenceFresh(
        obs: io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceStep,
        coverage: Map<FamilyCoverageKey, FamilyCoverageStatus>,
    ): Boolean {
        if (obs.source == FamilyEvidenceSource.CURATED_HISTORICAL) return true
        return coverage[FamilyCoverageKey(obs.ownerId, obs.source, obs.slot)] != FamilyCoverageStatus.UNAVAILABLE
    }

    private fun buildFamilyFacts(
        explanation: io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipExplanation?,
        familyCoverageBySlot: Map<FamilyCoverageKey, FamilyCoverageStatus>,
    ): FamilyFactsOutcome {
        if (explanation != null && explanation.supportedPaths.isNotEmpty()) {
            val evaluated = explanation.supportedPaths.map { path ->
                evaluateFamilyPath(explanation.heroAId, path, familyCoverageBySlot)
            }
            val (siblingPaths, otherPaths) = evaluated.partition {
                it.code == LookupFactCode.SIBLING ||
                    it.code == LookupFactCode.BROTHER ||
                    it.code == LookupFactCode.SISTER
            }

            val result = mutableListOf<LookupFactDto>()
            var incomplete = false

            if (siblingPaths.isNotEmpty()) {
                val winningStatus = if (siblingPaths.any { it.status == LookupFactStatus.ACTIVE }) {
                    LookupFactStatus.ACTIVE
                } else {
                    LookupFactStatus.LAST_KNOWN
                }
                val winningPaths = siblingPaths.filter { it.status == winningStatus }
                val explicitCodes = winningPaths.mapNotNullTo(linkedSetOf()) { it.explicitForwardSiblingCode }
                val code = when {
                    explicitCodes.size == 1 -> explicitCodes.single()
                    else -> LookupFactCode.SIBLING
                }
                val certainties = if (winningStatus == LookupFactStatus.ACTIVE) {
                    winningPaths.mapNotNullTo(linkedSetOf()) { it.freshCertainty }
                } else {
                    emptySet()
                }
                val certainty = if (certainties.size == 1) certainties.single() else null
                val source = winningPaths.minBy { sourceRank(it.source) }.source

                if (winningStatus == LookupFactStatus.LAST_KNOWN ||
                    (certainty == null && siblingPaths.any { it.certaintyDegradedByStale }) ||
                    (code == LookupFactCode.SIBLING && siblingPaths.any { it.siblingRoleDegraded })
                ) {
                    incomplete = true
                }
                result += LookupFactDto(
                    category = LookupFactCategory.FAMILY,
                    code = code,
                    source = source,
                    status = winningStatus,
                    siblingCertainty = certainty,
                )
            }

            val groupedOther = otherPaths.groupBy { it.code to it.lineage }
            for ((codeAndLineage, group) in groupedOther) {
                val winningStatus = if (group.any { it.status == LookupFactStatus.ACTIVE }) {
                    LookupFactStatus.ACTIVE
                } else {
                    LookupFactStatus.LAST_KNOWN
                }
                val winningPaths = group.filter { it.status == winningStatus }
                val source = winningPaths.minBy { sourceRank(it.source) }.source
                if (winningStatus == LookupFactStatus.LAST_KNOWN ||
                    winningPaths.any { it.roleOrLineageDegradedByStale }
                ) {
                    incomplete = true
                }
                result += LookupFactDto(
                    category = LookupFactCategory.FAMILY,
                    code = codeAndLineage.first,
                    source = source,
                    status = winningStatus,
                    lineage = codeAndLineage.second,
                )
            }

            return FamilyFactsOutcome(result, incomplete)
        }
        return FamilyFactsOutcome(emptyList(), incomplete = false)
    }

    private fun evaluateFamilyPath(
        selectedHeroId: String,
        path: FamilyKinshipPath,
        coverage: Map<FamilyCoverageKey, FamilyCoverageStatus>,
    ): EvaluatedPath {
        val baseKey = path.toFactKey()
        val pathFresh = path.steps.all { step ->
            step.evidence.any { isEvidenceFresh(it, coverage) }
        }
        val status = if (pathFresh) LookupFactStatus.ACTIVE else LookupFactStatus.LAST_KNOWN
        fun relevantObs(
            list: List<io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceStep>,
        ): List<io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceStep> =
            if (pathFresh) list.filter { isEvidenceFresh(it, coverage) } else list

        // F2a: Specific parent role (FATHER / MOTHER) requires fresh FATHER / MOTHER evidence;
        // a reverse CHILD edge confirms PARENT only.
        var effectiveCode = baseKey.code
        var roleDegraded = false
        var roleEvidenceUsed = emptyList<io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceStep>()
        if (path.kind == FamilyKinshipKind.PARENT && path.steps.isNotEmpty()) {
            val parentRoleObs = relevantObs(path.steps.first().evidence).filter {
                it.role == FamilyEdgeRole.FATHER || it.role == FamilyEdgeRole.MOTHER
            }
            val distinctRoles = parentRoleObs.mapTo(linkedSetOf()) { it.role }
            effectiveCode = when {
                distinctRoles.size == 1 && distinctRoles.single() == FamilyEdgeRole.FATHER -> LookupFactCode.FATHER
                distinctRoles.size == 1 && distinctRoles.single() == FamilyEdgeRole.MOTHER -> LookupFactCode.MOTHER
                else -> LookupFactCode.PARENT
            }
            roleDegraded = pathFresh && baseKey.code != LookupFactCode.PARENT && effectiveCode == LookupFactCode.PARENT
            if (effectiveCode != LookupFactCode.PARENT) {
                roleEvidenceUsed = parentRoleObs
            }
        }

        // F2a: Lineage (PATERNAL / MATERNAL) requires fresh FATHER / MOTHER evidence on the lineage-defining step.
        var effectiveLineage: LookupLineage? = null
        var lineageDegraded = false
        var lineageEvidenceUsed = emptyList<io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceStep>()
        if (baseKey.lineage != null && path.steps.isNotEmpty()) {
            val lineageStep = when (path.kind) {
                FamilyKinshipKind.GRANDCHILD, FamilyKinshipKind.SIBLING_CHILD -> path.steps.last()
                else -> path.steps.first()
            }
            val lineageRoleObs = relevantObs(lineageStep.evidence).filter {
                it.role == FamilyEdgeRole.FATHER || it.role == FamilyEdgeRole.MOTHER
            }
            val distinctLineageRoles = lineageRoleObs.mapTo(linkedSetOf()) { it.role }
            effectiveLineage = when {
                distinctLineageRoles.size == 1 && distinctLineageRoles.single() == FamilyEdgeRole.FATHER -> LookupLineage.PATERNAL
                distinctLineageRoles.size == 1 && distinctLineageRoles.single() == FamilyEdgeRole.MOTHER -> LookupLineage.MATERNAL
                else -> null
            }
            lineageDegraded = pathFresh && effectiveLineage == null
            if (effectiveLineage != null) {
                lineageEvidenceUsed = lineageRoleObs
            }
        }

        // F4a: Track whether any forward BROTHER/SISTER edge existed vs remains fresh.
        val allForwardSiblingObs = if (path.kind == FamilyKinshipKind.SIBLING) {
            path.steps
                .flatMap { it.evidence }
                .filter { obs ->
                    obs.ownerId == selectedHeroId &&
                        (obs.role == FamilyEdgeRole.BROTHER || obs.role == FamilyEdgeRole.SISTER)
                }
        } else {
            emptyList()
        }
        val hasAnyForwardSiblingEdge = allForwardSiblingObs.isNotEmpty()
        val relevantForwardSiblingObs = relevantObs(allForwardSiblingObs)
        val forwardRoles = relevantForwardSiblingObs.mapTo(linkedSetOf()) { it.role }
        val explicitForwardSiblingCode = when {
            forwardRoles.size == 1 && forwardRoles.single() == FamilyEdgeRole.BROTHER -> LookupFactCode.BROTHER
            forwardRoles.size == 1 && forwardRoles.single() == FamilyEdgeRole.SISTER -> LookupFactCode.SISTER
            else -> null
        }
        val siblingRoleDegraded = pathFresh && hasAnyForwardSiblingEdge && explicitForwardSiblingCode == null
        val siblingRoleEvidenceUsed = if (explicitForwardSiblingCode != null) relevantForwardSiblingObs else emptyList()

        // Check classificationEvidence per required (childId, parentId) link for FULL / HALF certainty.
        val hasRawCertainty = baseKey.siblingCertainty != null
        val classificationGroups = if (hasRawCertainty && path.classificationEvidence.isNotEmpty()) {
            path.classificationEvidence
                .groupBy { obs ->
                    if (obs.role == FamilyEdgeRole.CHILD) {
                        obs.targetId to obs.ownerId
                    } else {
                        obs.ownerId to obs.targetId
                    }
                }
                .values
                .toList()
        } else {
            emptyList()
        }
        val classificationFresh = classificationGroups.all { linkObs ->
            linkObs.any { isEvidenceFresh(it, coverage) }
        }
        val freshCertainty = if (pathFresh && hasRawCertainty && classificationFresh) {
            baseKey.siblingCertainty
        } else {
            null
        }
        val certaintyDegraded = hasRawCertainty && (!pathFresh || !classificationFresh)

        // F2a: Component-wise source resolution — each required component uses its best source,
        // and the overall path takes the weakest (highest rank) required source.
        val componentRanks = mutableListOf<Int>()
        for (step in path.steps) {
            relevantObs(step.evidence).minOfOrNull { sourceRank(it.source) }?.let { componentRanks += it }
        }
        if (roleEvidenceUsed.isNotEmpty()) {
            componentRanks += roleEvidenceUsed.minOf { sourceRank(it.source) }
        }
        if (lineageEvidenceUsed.isNotEmpty()) {
            componentRanks += lineageEvidenceUsed.minOf { sourceRank(it.source) }
        }
        if (siblingRoleEvidenceUsed.isNotEmpty()) {
            componentRanks += siblingRoleEvidenceUsed.minOf { sourceRank(it.source) }
        }
        if (freshCertainty != null) {
            for (linkObs in classificationGroups) {
                relevantObs(linkObs).minOfOrNull { sourceRank(it.source) }?.let { componentRanks += it }
            }
        }
        val source = when (componentRanks.maxOrNull() ?: 0) {
            0 -> FamilyEvidenceSource.LIVE
            1 -> FamilyEvidenceSource.SCENARIO
            else -> FamilyEvidenceSource.CURATED_HISTORICAL
        }

        return EvaluatedPath(
            code = effectiveCode,
            lineage = effectiveLineage,
            status = status,
            source = source,
            explicitForwardSiblingCode = explicitForwardSiblingCode,
            hasAnyForwardSiblingEdge = hasAnyForwardSiblingEdge,
            siblingRoleDegraded = siblingRoleDegraded,
            freshCertainty = freshCertainty,
            certaintyDegradedByStale = certaintyDegraded,
            roleOrLineageDegradedByStale = roleDegraded || lineageDegraded,
        )
    }

    private fun buildHouseholdFact(
        selectedHeroId: String,
        partnerId: String,
        viewerHeroId: String,
        regularRetainers: Set<String>,
        borrowedRetainers: Set<String>,
        retainersUnavailable: Boolean,
        borrowedUnavailable: Boolean,
    ): LookupFactDto? {
        val allRetainers = regularRetainers + borrowedRetainers
        return when {
            selectedHeroId == viewerHeroId && partnerId in allRetainers -> {
                val isBorrowed = partnerId in borrowedRetainers
                val isLastKnown = if (isBorrowed) {
                    borrowedUnavailable || (partnerId in regularRetainers && retainersUnavailable)
                } else {
                    retainersUnavailable
                }
                LookupFactDto(
                    category = LookupFactCategory.HOUSEHOLD,
                    code = if (isBorrowed) LookupFactCode.BORROWED_RETAINER else LookupFactCode.HOUSEHOLD_RETAINER,
                    source = FamilyEvidenceSource.LIVE,
                    status = if (isLastKnown) LookupFactStatus.LAST_KNOWN else LookupFactStatus.ACTIVE,
                )
            }
            partnerId == viewerHeroId && selectedHeroId in allRetainers -> {
                val onlyBorrowed = selectedHeroId in borrowedRetainers && selectedHeroId !in regularRetainers
                val isLastKnown = if (onlyBorrowed) borrowedUnavailable else retainersUnavailable
                LookupFactDto(
                    category = LookupFactCategory.HOUSEHOLD,
                    code = LookupFactCode.HOUSEHOLD_PRINCIPAL,
                    source = FamilyEvidenceSource.LIVE,
                    status = if (isLastKnown) LookupFactStatus.LAST_KNOWN else LookupFactStatus.ACTIVE,
                )
            }
            selectedHeroId != viewerHeroId && partnerId != viewerHeroId &&
                selectedHeroId in regularRetainers && partnerId in regularRetainers -> {
                // F1: Both NPCs must be confirmed together in the primary HOUSEHOLD_RETAINERS roster.
                // Stale BORROWED_RETAINERS entries never create NPC-to-NPC fellow-retainer links.
                LookupFactDto(
                    category = LookupFactCategory.HOUSEHOLD,
                    code = LookupFactCode.FELLOW_RETAINER,
                    source = FamilyEvidenceSource.LIVE,
                    status = if (retainersUnavailable) LookupFactStatus.LAST_KNOWN else LookupFactStatus.ACTIVE,
                )
            }
            else -> null
        }
    }

    private fun isClanIncomplete(
        coverage: Map<OrgCoverageKey, OrganizationCoverageStatus>,
        clanId: String,
    ): Boolean =
        isSlotUnavailable(coverage, OrganizationScope.CLAN, clanId, OrganizationEvidenceSlot.CLAN_HEAD) ||
            isSlotUnavailable(coverage, OrganizationScope.CLAN, clanId, OrganizationEvidenceSlot.CLAN_MEMBERS)

    private fun isSlotUnavailable(
        coverage: Map<OrgCoverageKey, OrganizationCoverageStatus>,
        scope: OrganizationScope,
        orgId: String,
        slot: OrganizationEvidenceSlot,
    ): Boolean =
        coverage[OrgCoverageKey(scope, orgId, OrganizationEvidenceSource.LIVE, slot)] == OrganizationCoverageStatus.UNAVAILABLE

    private fun FamilyKinshipPath.toFactKey(): FamilyFactKey {
        val code = when (kind) {
            FamilyKinshipKind.PARENT -> when (parentalRole) {
                ParentalRole.FATHER -> LookupFactCode.FATHER
                ParentalRole.MOTHER -> LookupFactCode.MOTHER
                ParentalRole.UNSPECIFIED, null -> LookupFactCode.PARENT
            }
            FamilyKinshipKind.CHILD -> LookupFactCode.CHILD
            FamilyKinshipKind.SIBLING -> when (explicitSiblingRole) {
                FamilyEdgeRole.BROTHER -> LookupFactCode.BROTHER
                FamilyEdgeRole.SISTER -> LookupFactCode.SISTER
                else -> LookupFactCode.SIBLING
            }
            FamilyKinshipKind.GRANDPARENT -> LookupFactCode.GRANDPARENT
            FamilyKinshipKind.GRANDCHILD -> LookupFactCode.GRANDCHILD
            FamilyKinshipKind.PARENT_SIBLING -> LookupFactCode.PARENT_SIBLING
            FamilyKinshipKind.SIBLING_CHILD -> LookupFactCode.SIBLING_CHILD
            FamilyKinshipKind.FIRST_COUSIN -> LookupFactCode.FIRST_COUSIN
            FamilyKinshipKind.PARENT_FIRST_COUSIN -> LookupFactCode.PARENT_FIRST_COUSIN
            FamilyKinshipKind.FIRST_COUSIN_CHILD -> LookupFactCode.FIRST_COUSIN_CHILD
        }
        val mappedLineage = when (lineage) {
            KinshipLineage.PATERNAL -> LookupLineage.PATERNAL
            KinshipLineage.MATERNAL -> LookupLineage.MATERNAL
            KinshipLineage.UNSPECIFIED -> null
        }.takeUnless {
            kind == FamilyKinshipKind.PARENT || kind == FamilyKinshipKind.CHILD || kind == FamilyKinshipKind.SIBLING
        }
        val mappedCertainty = when (siblingCertainty) {
            SiblingCertainty.FULL -> LookupSiblingCertainty.FULL
            SiblingCertainty.HALF -> LookupSiblingCertainty.HALF
            SiblingCertainty.UNRESOLVED, null -> null
        }
        return FamilyFactKey(code, mappedLineage, mappedCertainty)
    }

    private fun FamilyKinshipPath.resolveSource(): FamilyEvidenceSource {
        // D3: Qualify as CURATED_HISTORICAL only when this path actually depends on curated edges.
        val stepDependsOnCurated = steps.any { step ->
            step.evidence.isNotEmpty() && step.evidence.all { it.source == FamilyEvidenceSource.CURATED_HISTORICAL }
        }
        val classificationDependsOnCurated =
            classificationEvidence.isNotEmpty() &&
                classificationEvidence.all { it.source == FamilyEvidenceSource.CURATED_HISTORICAL }
        if (stepDependsOnCurated || classificationDependsOnCurated) {
            return FamilyEvidenceSource.CURATED_HISTORICAL
        }
        val allObs = steps.flatMap { it.evidence } + classificationEvidence
        return if (allObs.any { it.source == FamilyEvidenceSource.LIVE }) {
            FamilyEvidenceSource.LIVE
        } else {
            FamilyEvidenceSource.SCENARIO
        }
    }

    // Prefer non-curated (LIVE > SCENARIO) over CURATED_HISTORICAL when deduplicating identical facts.
    private fun sourceRank(source: FamilyEvidenceSource): Int = when (source) {
        FamilyEvidenceSource.LIVE -> 0
        FamilyEvidenceSource.SCENARIO -> 1
        FamilyEvidenceSource.CURATED_HISTORICAL -> 2
    }

    private fun BondType.toFactCode(): LookupFactCode = when (this) {
        BondType.SPOUSE -> LookupFactCode.SPOUSE
        BondType.LOVER -> LookupFactCode.LOVER
        BondType.BELOVED -> LookupFactCode.BELOVED
        BondType.SWORN_BOND -> LookupFactCode.SWORN_BOND
    }

    private fun RelationLevel.isHostile(): Boolean = when (this) {
        RelationLevel.AT_ODDS,
        RelationLevel.GRUDGE,
        RelationLevel.ANTAGONISTIC,
        RelationLevel.BITTER_ENEMIES,
        RelationLevel.MORTAL_ENEMIES,
        RelationLevel.BLOOD_FEUD,
        -> true
        else -> false
    }

    private fun orderFacts(facts: List<LookupFactDto>): List<LookupFactDto> =
        facts.distinct().sortedWith(
            compareBy<LookupFactDto> { factCategoryRank(it.category) }
                .thenBy { factCodeRank(it.code) }
                .thenBy { it.clanId?.value.orEmpty() },
        )

    private fun factCategoryRank(category: LookupFactCategory): Int = when (category) {
        LookupFactCategory.BOND -> 0
        LookupFactCategory.FAMILY -> 1
        LookupFactCategory.HOUSEHOLD -> 2
        LookupFactCategory.CLAN -> 3
        LookupFactCategory.HOSTILE -> 4
    }

    private fun factCodeRank(code: LookupFactCode): Int = when (code) {
        LookupFactCode.SPOUSE -> 0
        LookupFactCode.LOVER -> 1
        LookupFactCode.BELOVED -> 2
        LookupFactCode.SWORN_BOND -> 3
        LookupFactCode.FATHER -> 10
        LookupFactCode.MOTHER -> 11
        LookupFactCode.PARENT -> 12
        LookupFactCode.CHILD -> 13
        LookupFactCode.BROTHER -> 14
        LookupFactCode.SISTER -> 15
        LookupFactCode.SIBLING -> 16
        LookupFactCode.GRANDPARENT -> 17
        LookupFactCode.GRANDCHILD -> 18
        LookupFactCode.PARENT_SIBLING -> 19
        LookupFactCode.SIBLING_CHILD -> 20
        LookupFactCode.FIRST_COUSIN -> 21
        LookupFactCode.PARENT_FIRST_COUSIN -> 22
        LookupFactCode.FIRST_COUSIN_CHILD -> 23
        LookupFactCode.HOUSEHOLD_PRINCIPAL -> 30
        LookupFactCode.BORROWED_RETAINER -> 31
        LookupFactCode.HOUSEHOLD_RETAINER -> 32
        LookupFactCode.FELLOW_RETAINER -> 33
        LookupFactCode.CLAN_HEAD -> 40
        LookupFactCode.CLAN_MEMBER -> 41
        LookupFactCode.CLANMATE -> 42
        LookupFactCode.CLAN_AFFILIATION -> 43
        LookupFactCode.HOSTILE -> 50
    }
}
