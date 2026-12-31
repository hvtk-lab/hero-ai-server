package io.github.hvtklab.heroai.server.domain.social

import io.github.hvtklab.heroai.server.domain.social.model.DatedOrganizationAffiliation
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationAffiliationExplanation
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationScope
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
        organizationScope: OrganizationScope? = null,
        organizationId: String? = null,
    ): OrganizationAffiliationExplanation {
        require((organizationScope == null) == (organizationId == null)) {
            "Provide both organizationScope and organizationId, or neither."
        }
        val affiliations = edges
            .asSequence()
            .filter { it.campaignKey == campaignKey && !it.isReverted }
            .filter { it.observedDay <= cutoffDay && (it.endedDay == null || it.endedDay > cutoffDay) }
            .filter { heroId == null || it.heroId == heroId }
            .filter {
                organizationScope == null ||
                    (it.organizationScope == organizationScope && it.organizationId == organizationId)
            }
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

        val activeOrgKeys = if (heroId == null || organizationScope != null) {
            null
        } else {
            affiliations.map { it.organizationScope to it.organizationId }.toSet()
        }

        val slots = coverage
            .asSequence()
            .filter { it.campaignKey == campaignKey && !it.isReverted && it.observedDay <= cutoffDay }
            .filter { row ->
                when {
                    organizationScope != null ->
                        row.organizationScope == organizationScope && row.organizationId == organizationId
                    activeOrgKeys != null ->
                        (row.organizationScope to row.organizationId) in activeOrgKeys
                    else -> true
                }
            }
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

/**
 * Atomically loads non-reverted organization edges and latest coverage at [day] in a single Room `@Transaction`
 * and resolves dated affiliations for the whole campaign, a single hero, or a specific `(organizationScope, organizationId)`.
 */
suspend fun OrganizationEvidenceDao.explainAffiliations(
    campaignKey: String,
    day: Int,
    heroId: String? = null,
    organizationScope: OrganizationScope? = null,
    organizationId: String? = null,
): OrganizationAffiliationExplanation {
    val snapshot = if (heroId == null) {
        snapshotAt(campaignKey, day)
    } else {
        snapshotByHeroAt(campaignKey, heroId, day)
    }
    return OrganizationAffiliationResolver.resolve(
        campaignKey = campaignKey,
        cutoffDay = day,
        edges = snapshot.edges,
        coverage = snapshot.coverage,
        heroId = heroId,
        organizationScope = organizationScope,
        organizationId = organizationId,
    )
}
