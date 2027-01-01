package io.github.hvtklab.heroai.server.domain.social.model

/** Independent organization scope so clans and personal households never merge. */
enum class OrganizationScope {
    CLAN,
    PLAYER_HOUSEHOLD,
}

/** Origin of an organization or retainer observation on the wire. */
enum class OrganizationEvidenceSource {
    SCENARIO,
    LIVE,
}

/** Independent observation slot captured for one (scope, organizationId, source). */
enum class OrganizationEvidenceSlot {
    CLAN_HEAD,
    CLAN_MEMBERS,
    HOUSEHOLD_RETAINERS,
    BORROWED_RETAINERS,
}

/** Availability outcome alias kept for source clarity; backed by shared [EvidenceCoverageStatus]. */
typealias OrganizationCoverageStatus = EvidenceCoverageStatus

/** Directed membership or service role held by a hero in an organization. */
enum class OrganizationEdgeRole {
    CLAN_HEAD,
    CLAN_MEMBER,
    HOUSEHOLD_RETAINER,
    BORROWED_RETAINER,
}

/** One dated organization/service role active for a hero at a cutoff day. */
data class DatedOrganizationAffiliation(
    val organizationScope: OrganizationScope,
    val organizationId: String,
    val heroId: String,
    val source: OrganizationEvidenceSource,
    val slot: OrganizationEvidenceSlot,
    val role: OrganizationEdgeRole,
    val observedDay: Int,
    val effectiveDay: Int? = null,
)

/** Latest slot availability status at a cutoff day. */
data class OrganizationSlotCoverage(
    val organizationScope: OrganizationScope,
    val organizationId: String,
    val source: OrganizationEvidenceSource,
    val slot: OrganizationEvidenceSlot,
    val status: OrganizationCoverageStatus,
    val observedDay: Int,
)

/** Cutoff explanation of a hero's (or campaign's) organization memberships and retainer service. */
data class OrganizationAffiliationExplanation(
    val campaignKey: String,
    val cutoffDay: Int,
    val affiliations: List<DatedOrganizationAffiliation>,
    val coverage: List<OrganizationSlotCoverage>,
)
