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
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CuratedGenealogyCatalogue
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.model.DatedOrganizationAffiliation
import io.github.hvtklab.heroai.server.domain.social.model.FamilyCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipKind
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipPath
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.KinshipLineage
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationAffiliationExplanation
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationScope
import io.github.hvtklab.heroai.server.domain.social.model.ParentalRole
import io.github.hvtklab.heroai.server.domain.social.model.SiblingCertainty
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationStatus
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SpecialRelationEntity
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
    fun project(
        selectedHeroId: String,
        viewerHeroId: String,
        directory: Map<String, HeroDirectoryEntry>,
        relationships: List<RelationshipEntity>,
        specialRelations: List<SpecialRelationEntity>,
        preparedFamily: PreparedFamilyEvidence?,
        familyCoverage: List<FamilyEvidenceCoverageEntity>,
        organizations: OrganizationAffiliationExplanation?,
    ): SocialLookupDto {
        val relationshipsByPartner = linkedMapOf<String, RelationshipEntity>()
        for (rel in relationships) {
            val partnerId = when (selectedHeroId) {
                rel.heroAId -> rel.heroBId
                rel.heroBId -> rel.heroAId
                else -> continue
            }
            relationshipsByPartner[partnerId] = rel
        }

        val activeBondsByPartner = linkedMapOf<String, MutableList<SpecialRelationType>>()
        val legacyBloodByPartner = linkedMapOf<String, SpecialRelationType>()
        for (row in specialRelations) {
            if (row.ownerId != selectedHeroId) continue
            if (row.role.isBloodRelative) {
                // Blood kinship survives deceased status; active rows overwrite earlier ones.
                if (row.status == SpecialRelationStatus.ACTIVE || row.partnerId !in legacyBloodByPartner) {
                    legacyBloodByPartner[row.partnerId] = row.role
                }
            } else if (row.status == SpecialRelationStatus.ACTIVE) {
                val list = activeBondsByPartner.getOrPut(row.partnerId) { mutableListOf() }
                if (row.role !in list) list += row.role
            }
        }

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

        val viewerHouseholdOrgId = playerHouseholdOrgId(viewerHeroId)
        if (organizations != null) {
            for (aff in organizations.affiliations) {
                when (aff.organizationScope) {
                    OrganizationScope.CLAN -> {
                        when (aff.source) {
                            OrganizationEvidenceSource.LIVE -> {
                                liveClanMembers
                                    .getOrPut(aff.organizationId) { linkedMapOf() }
                                    .getOrPut(aff.heroId) { linkedSetOf() }
                                    .add(aff.role)
                                liveClansByHero.getOrPut(aff.heroId) { linkedSetOf() }.add(aff.organizationId)
                            }
                            OrganizationEvidenceSource.SCENARIO -> {
                                scenarioClanMembers
                                    .getOrPut(aff.organizationId) { linkedMapOf() }
                                    .getOrPut(aff.heroId) { linkedSetOf() }
                                    .add(aff.role)
                                scenarioClansByHero.getOrPut(aff.heroId) { linkedSetOf() }.add(aff.organizationId)
                            }
                        }
                    }
                    OrganizationScope.PLAYER_HOUSEHOLD -> {
                        // D2: Only the active player's household is visible; never leak private NPC households.
                        if (aff.organizationId == viewerHouseholdOrgId && aff.source == OrganizationEvidenceSource.LIVE) {
                            when (aff.role) {
                                OrganizationEdgeRole.HOUSEHOLD_RETAINER -> playerHouseholdRetainers += aff.heroId
                                OrganizationEdgeRole.BORROWED_RETAINER -> playerHouseholdBorrowed += aff.heroId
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
        candidates += relationshipsByPartner.keys
        candidates += activeBondsByPartner.keys
        candidates += legacyBloodByPartner.keys
        if (preparedFamily != null) {
            candidates += preparedFamily.graph.cleanNeighborhood(selectedHeroId, maxHops = 5)
        }
        // Live clan peers (scenario-only clan peers are never row-creating per D4).
        for (clanId in liveClansByHero[selectedHeroId].orEmpty()) {
            candidates += liveClanMembers[clanId]?.keys.orEmpty()
        }
        // Player household peers visible to viewerHeroId.
        if (selectedHeroId == viewerHeroId) {
            candidates += allPlayerRetainers
        } else if (selectedHeroId in allPlayerRetainers) {
            candidates += viewerHeroId
            candidates += allPlayerRetainers
        }
        candidates.remove(selectedHeroId)

        val notices = linkedSetOf<LookupCoverageNotice>()
        val selectedLiveClans = liveClansByHero[selectedHeroId].orEmpty()
        val selectedScenarioClans = scenarioClansByHero[selectedHeroId].orEmpty()
        val selectedAllClans = selectedLiveClans + selectedScenarioClans

        // Family coverage notice if selected officer has an unavailable family slot.
        if (familyCoverage.any { it.ownerId == selectedHeroId && it.status == FamilyCoverageStatus.UNAVAILABLE }) {
            notices += LookupCoverageNotice.FAMILY_INCOMPLETE
        }
        // Household coverage notice if selected officer participates in player's household and a live read failed.
        if ((selectedHeroId == viewerHeroId || selectedHeroId in allPlayerRetainers) &&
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

        for (partnerId in candidates) {
            if (CuratedGenealogyCatalogue.isPlaceholderId(partnerId)) continue
            val dirEntry = directory[partnerId]
            val rel = relationshipsByPartner[partnerId]
            val hasStoredRecord = rel != null || partnerId in activeBondsByPartner || partnerId in legacyBloodByPartner
            if (dirEntry == null && !hasStoredRecord) {
                // Unknown intermediary outside real world directory and stored records.
                continue
            }

            val rowFacts = mutableListOf<LookupFactDto>()
            val detailsOnlyFacts = mutableListOf<LookupFactDto>()
            val filters = linkedSetOf<LookupFilter>()

            // 1. Mutable bonds (preserving simultaneous bonds).
            val bonds = linkedSetOf<SpecialRelationType>()
            bonds += activeBondsByPartner[partnerId].orEmpty()
            rel?.specialRole?.takeIf { !it.isBloodRelative }?.let { bonds += it }
            for (bond in orderedBonds(bonds)) {
                rowFacts += LookupFactDto(
                    category = LookupFactCategory.BOND,
                    code = bond.toFactCode(),
                    status = LookupFactStatus.ACTIVE,
                )
                filters += LookupFilter.BONDS
            }

            // 2. Family kinship paths (via #66 + #68 curated verification).
            val familyExplanation = preparedFamily?.explain(selectedHeroId, partnerId)
            val familyFacts = buildFamilyFacts(
                selectedHeroId = selectedHeroId,
                partnerId = partnerId,
                preparedFamily = preparedFamily,
                explanation = familyExplanation,
                legacyBloodRole = resolveLegacyBloodRole(selectedHeroId, rel, legacyBloodByPartner[partnerId]),
            )
            if (familyFacts.isNotEmpty()) {
                rowFacts += familyFacts
                filters += LookupFilter.FAMILY
            }

            // 3. Score & hostility (keeping capAtBestFriend rule intact).
            val scoreDto = rel?.let { entity ->
                val useBToA = selectedHeroId == entity.heroBId
                val metrics = if (useBToA) {
                    RelationMetrics(entity.favorBToA, entity.respectBToA, entity.gratitudeBToA, entity.approvalBToA)
                } else {
                    RelationMetrics(entity.favor, entity.respect, entity.gratitude, entity.approval)
                }
                val stage = if (useBToA) entity.stageBToA else entity.stageAToB
                val primarySpecialRole = bonds.firstOrNull()
                    ?: resolveLegacyBloodRole(selectedHeroId, entity, legacyBloodByPartner[partnerId])
                val capAtBestFriend = preparedFamily != null &&
                    entity.specialRole == null &&
                    bonds.isEmpty() &&
                    legacyBloodByPartner[partnerId] == null &&
                    preparedFamily.hasConfirmedKinship(entity.heroAId, entity.heroBId)
                val level = FriendshipStages.levelForPoints(
                    points = metrics.total,
                    stage = stage,
                    specialRole = primarySpecialRole,
                    capAtBestFriend = capAtBestFriend,
                )
                SocialLookupScoreDto(
                    metrics = metrics,
                    relationStage = stage,
                    relationLevel = level,
                )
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
                selectedHeroId = selectedHeroId,
                partnerId = partnerId,
                viewerHeroId = viewerHeroId,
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
            val sharedLiveClans = selectedLiveClans.intersect(liveClansByHero[partnerId].orEmpty()).sorted()
            for (clanId in sharedLiveClans) {
                val rolesSelected = liveClanMembers[clanId]?.get(selectedHeroId).orEmpty()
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
            val sharedScenarioOnlyClans = selectedScenarioClans
                .intersect(scenarioClansByHero[partnerId].orEmpty())
                .filterNot { it in sharedLiveClans }
                .sorted()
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
            val partnerLiveClans = liveClansByHero[partnerId].orEmpty()
            val partnerScenarioClans = scenarioClansByHero[partnerId].orEmpty()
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
            selectedHeroId = HeroId(selectedHeroId),
            viewerHeroId = HeroId(viewerHeroId),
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

    private fun buildFamilyFacts(
        selectedHeroId: String,
        partnerId: String,
        preparedFamily: PreparedFamilyEvidence?,
        explanation: io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipExplanation?,
        legacyBloodRole: SpecialRelationType?,
    ): List<LookupFactDto> {
        if (explanation != null && explanation.supportedPaths.isNotEmpty()) {
            val bestSourceByKey = linkedMapOf<FamilyFactKey, FamilyEvidenceSource>()
            for (path in explanation.supportedPaths) {
                var key = path.toFactKey()
                // D7: Preserve confirmed explicit BROTHER/SISTER role from directed special_relations when
                // a derived shared-parent sibling path has no explicit gender role on the edge itself.
                if (key.code == LookupFactCode.SIBLING &&
                    (legacyBloodRole == SpecialRelationType.BROTHER || legacyBloodRole == SpecialRelationType.SISTER)
                ) {
                    key = key.copy(code = legacyBloodRole.toFactCode())
                }
                val source = path.resolveSource()
                val existing = bestSourceByKey[key]
                if (existing == null || sourceRank(source) < sourceRank(existing)) {
                    bestSourceByKey[key] = source
                }
            }
            return bestSourceByKey.entries.map { (key, source) ->
                LookupFactDto(
                    category = LookupFactCategory.FAMILY,
                    code = key.code,
                    source = source,
                    status = LookupFactStatus.ACTIVE,
                    lineage = key.lineage,
                    siblingCertainty = key.siblingCertainty,
                )
            }
        }

        // Never resurrect a quarantined claim from a legacy blood label.
        if (explanation != null && explanation.quarantinedClaims.isNotEmpty()) {
            return emptyList()
        }
        // Only fall back to legacy blood role when no family evidence edges exist for either hero.
        val hasGraphEvidence = preparedFamily != null &&
            (preparedFamily.graph.hasEvidenceForHero(selectedHeroId) || preparedFamily.graph.hasEvidenceForHero(partnerId))
        if (!hasGraphEvidence && legacyBloodRole != null && legacyBloodRole.isBloodRelative) {
            return listOf(
                LookupFactDto(
                    category = LookupFactCategory.FAMILY,
                    code = legacyBloodRole.toFactCode(),
                    source = FamilyEvidenceSource.LIVE,
                    status = LookupFactStatus.ACTIVE,
                ),
            )
        }
        return emptyList()
    }

    private fun resolveLegacyBloodRole(
        selectedHeroId: String,
        relationship: RelationshipEntity?,
        directedBloodRole: SpecialRelationType?,
    ): SpecialRelationType? {
        if (directedBloodRole != null && directedBloodRole.isBloodRelative) return directedBloodRole
        val relRole = relationship?.specialRole ?: return null
        if (!relRole.isBloodRelative) return null
        // Canonical blood label on RelationshipEntity describes B from A; never mirror onto A.
        return if (relationship.heroBId == selectedHeroId) null else relRole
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
                selectedHeroId in allRetainers && partnerId in allRetainers -> {
                val eitherOnlyBorrowed =
                    (selectedHeroId in borrowedRetainers && selectedHeroId !in regularRetainers) ||
                        (partnerId in borrowedRetainers && partnerId !in regularRetainers)
                val isLastKnown = retainersUnavailable || (eitherOnlyBorrowed && borrowedUnavailable)
                LookupFactDto(
                    category = LookupFactCategory.HOUSEHOLD,
                    code = LookupFactCode.FELLOW_RETAINER,
                    source = FamilyEvidenceSource.LIVE,
                    status = if (isLastKnown) LookupFactStatus.LAST_KNOWN else LookupFactStatus.ACTIVE,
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

    private fun orderedBonds(bonds: Set<SpecialRelationType>): List<SpecialRelationType> =
        bonds.sortedBy {
            when (it) {
                SpecialRelationType.SPOUSE -> 0
                SpecialRelationType.LOVER -> 1
                SpecialRelationType.BELOVED -> 2
                SpecialRelationType.SWORN_BOND -> 3
                else -> 4
            }
        }

    private fun SpecialRelationType.toFactCode(): LookupFactCode = when (this) {
        SpecialRelationType.SPOUSE -> LookupFactCode.SPOUSE
        SpecialRelationType.LOVER -> LookupFactCode.LOVER
        SpecialRelationType.BELOVED -> LookupFactCode.BELOVED
        SpecialRelationType.SWORN_BOND -> LookupFactCode.SWORN_BOND
        SpecialRelationType.FATHER -> LookupFactCode.FATHER
        SpecialRelationType.MOTHER -> LookupFactCode.MOTHER
        SpecialRelationType.CHILD -> LookupFactCode.CHILD
        SpecialRelationType.BROTHER -> LookupFactCode.BROTHER
        SpecialRelationType.SISTER -> LookupFactCode.SISTER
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
