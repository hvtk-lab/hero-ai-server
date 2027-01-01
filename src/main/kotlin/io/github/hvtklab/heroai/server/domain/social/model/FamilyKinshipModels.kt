package io.github.hvtklab.heroai.server.domain.social.model

/** Direction in which a stored directed edge (`owner_id -> target_id`) is traversed for a step. */
enum class FamilyEvidenceDirection {
    FORWARD,
    REVERSE,
}

/** Parental role established by descent evidence; stays `UNSPECIFIED` when only reverse `CHILD` edges exist. */
enum class ParentalRole {
    FATHER,
    MOTHER,
    UNSPECIFIED,
}

/** Descent side of a kinship path relative to the queried hero. */
enum class KinshipLineage {
    PATERNAL,
    MATERNAL,
    UNSPECIFIED,
}

/** Structural kinship kind resolved from `heroA` to `heroB`. */
enum class FamilyKinshipKind {
    PARENT,
    CHILD,
    SIBLING,
    GRANDPARENT,
    GRANDCHILD,
    PARENT_SIBLING,
    SIBLING_CHILD,
    FIRST_COUSIN,
    PARENT_FIRST_COUSIN,
    FIRST_COUSIN_CHILD,
}

/** Step-level relationship in a derived kinship path. */
enum class FamilyPathStepRelation {
    PARENT,
    CHILD,
    EXPLICIT_SIBLING,
}

/** Whether two siblings are known to share both parents, share one with distinct other parents, or remain unresolved. */
enum class SiblingCertainty {
    FULL,
    HALF,
    UNRESOLVED,
}

/** Reason a family evidence edge was quarantined instead of entering supported paths. */
enum class FamilyQuarantineReason {
    SELF_PARENTAGE,
    SELF_SIBLING,
    DISJOINT_SIBLING_PARENTS,
    DUAL_PARENTAL_ROLE,
    CONFLICTING_FATHER,
    CONFLICTING_MOTHER,
    TOO_MANY_PARENTS,
    ANCESTRY_CYCLE,
}

/**
 * Single supporting observation along a step.
 * [observedDay] records when the source observed the link; [effectiveDay] remains `null` when unknown.
 */
data class FamilyEvidenceStep(
    val ownerId: String,
    val targetId: String,
    val source: FamilyEvidenceSource,
    val slot: FamilyEvidenceSlot,
    val role: FamilyEdgeRole,
    val direction: FamilyEvidenceDirection,
    val observedDay: Int,
    val effectiveDay: Int? = null,
    val unknownCode: Int? = null,
)

/** One genealogical hop between two heroes, carrying every non-quarantined observation supporting that hop. */
data class FamilyPathStep(
    val fromHeroId: String,
    val toHeroId: String,
    val relation: FamilyPathStepRelation,
    val parentalRole: ParentalRole = ParentalRole.UNSPECIFIED,
    val evidence: List<FamilyEvidenceStep>,
)

/** One distinct supported family path from `heroA` to `heroB`. */
data class FamilyKinshipPath(
    val kind: FamilyKinshipKind,
    val fromHeroId: String,
    val toHeroId: String,
    val lineage: KinshipLineage,
    val steps: List<FamilyPathStep>,
    val parentalRole: ParentalRole? = null,
    val siblingCertainty: SiblingCertainty? = null,
    val explicitSiblingRole: FamilyEdgeRole? = null,
    /** Off-path observations supporting the classification, in their original stored direction. */
    val classificationEvidence: List<FamilyEvidenceStep> = emptyList(),
)

/** Conflicting or impossible claim set aside from supported paths without deleting the underlying record. */
data class QuarantinedFamilyClaim(
    val ownerId: String,
    val targetId: String,
    val source: FamilyEvidenceSource,
    val slot: FamilyEvidenceSlot,
    val role: FamilyEdgeRole,
    val observedDay: Int,
    val effectiveDay: Int? = null,
    val reasons: Set<FamilyQuarantineReason>,
    val unknownCode: Int? = null,
)

/** Read-time availability status for one `(owner, source, slot)` at the cutoff day. */
data class FamilySlotCoverage(
    val ownerId: String,
    val source: FamilyEvidenceSource,
    val slot: FamilyEvidenceSlot,
    val status: FamilyCoverageStatus,
    val observedDay: Int,
)

/** Result of explaining how two heroes are related in one campaign on a given cutoff day. */
data class FamilyKinshipExplanation(
    val campaignKey: String,
    val heroAId: String,
    val heroBId: String,
    val cutoffDay: Int,
    val supportedPaths: List<FamilyKinshipPath>,
    val quarantinedClaims: List<QuarantinedFamilyClaim>,
    val coverage: List<FamilySlotCoverage> = emptyList(),
)
