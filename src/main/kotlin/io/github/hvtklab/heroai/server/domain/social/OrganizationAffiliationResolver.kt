package io.github.hvtklab.heroai.server.domain.social

import io.github.hvtklab.heroai.server.domain.social.model.DatedOrganizationAffiliation
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationAffiliationExplanation
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationSlotCoverage
import io.github.hvtklab.heroai.server.infra.database.dao.OrganizationEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceEdgeEntity

/**
 * Pure read-side resolver for dated clan membership, clan headship, and player household retainer service.
 * Keeps `observedDay` separate from unknown `effectiveDay` (`null`), preserves concurrent affiliations across
 * independent scopes, and never merges distinct rosters by shared surname or kinship.
 */
object OrganizationAffiliationResolver {
    fun resolve(
        campaignKey: String,
        cutoffDay: Int,
        edges: List<OrganizationEvidenceEdgeEntity>,
        coverage: List<OrganizationEvidenceCoverageEntity> = emptyList(),
        heroId: String? = null,
    ): OrganizationAffiliationExplanation {
        val affiliations = edges
            .asSequence()
            .filter { it.campaignKey == campaignKey && !it.isReverted }
            .filter { it.observedDay <= cutoffDay && (it.endedDay == null || it.endedDay > cutoffDay) }
            .filter { heroId == null || it.heroId == heroId }
            .map {
                DatedOrganizationAffiliation(
                    organizationScope = it.organizationScope,
                    organizationId = it.organizationId,
                    heroId = it.heroId,
                    source = it.source,
                    slot = it.slot,
                    role = it.role,
                    observedDay = it.observedDay,
                    effectiveDay = null,
                )
            }
            .distinct()
            .sortedWith(
                compareBy(
                    { it.organizationScope.name },
                    { it.organizationId },
                    { it.source.name },
                    { it.slot.name },
                    { it.role.name },
                    { it.heroId },
                    { it.observedDay },
                ),
            )
            .toList()

        val relevantOrgs = if (heroId == null) null else affiliations.map { it.organizationId }.toSet()
        val slots = coverage
            .asSequence()
            .filter { it.campaignKey == campaignKey && !it.isReverted && it.observedDay <= cutoffDay }
            .filter { relevantOrgs == null || it.organizationId in relevantOrgs }
            .map {
                OrganizationSlotCoverage(
                    organizationScope = it.organizationScope,
                    organizationId = it.organizationId,
                    source = it.source,
                    slot = it.slot,
                    status = it.status,
                    observedDay = it.observedDay,
                )
            }
            .distinct()
            .sortedWith(
                compareBy(
                    { it.organizationScope.name },
                    { it.organizationId },
                    { it.source.name },
                    { it.slot.name },
                    { it.observedDay },
                ),
            )
            .toList()

        return OrganizationAffiliationExplanation(
            campaignKey = campaignKey,
            cutoffDay = cutoffDay,
            affiliations = affiliations,
            coverage = slots,
        )
    }
}

/** Loads non-reverted organization edges and latest coverage at [day] for one hero or the whole campaign. */
suspend fun OrganizationEvidenceDao.explainAffiliations(
    campaignKey: String,
    day: Int,
    heroId: String? = null,
): OrganizationAffiliationExplanation = OrganizationAffiliationResolver.resolve(
    campaignKey = campaignKey,
    cutoffDay = day,
    edges = if (heroId == null) findEdgesAt(campaignKey, day) else findEdgesByHeroAt(campaignKey, heroId, day),
    coverage = findLatestCoverageAt(campaignKey, day),
    heroId = heroId,
)
