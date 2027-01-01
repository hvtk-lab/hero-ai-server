package io.github.hvtklab.heroai.server.domain.social.model

/** Canonical origin provenance for directed family evidence, shared with `hero-ai-contract`. */
typealias FamilyEvidenceSource = io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource

/** Independent observation slot captured for one owner and source. */
enum class FamilyEvidenceSlot {
    FATHERS,
    MOTHERS,
    CHILDREN,
    SIBLINGS,
    UNKNOWN_ROLE_CODES,
}

/** Availability outcome alias kept for source clarity; backed by shared [EvidenceCoverageStatus]. */
typealias FamilyCoverageStatus = EvidenceCoverageStatus

/** Directed role of target relative to owner (`UNKNOWN` carries an unmapped `unknownCode`). */
enum class FamilyEdgeRole {
    FATHER,
    MOTHER,
    CHILD,
    BROTHER,
    SISTER,
    SIBLING,
    UNKNOWN,
}
