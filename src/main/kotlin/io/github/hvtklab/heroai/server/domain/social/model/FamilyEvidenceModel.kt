package io.github.hvtklab.heroai.server.domain.social.model

/** Origin of a directed family observation on the wire. */
enum class FamilyEvidenceSource {
    SCENARIO,
    LIVE,
}

/** Independent observation slot captured for one owner and source. */
enum class FamilyEvidenceSlot {
    FATHERS,
    MOTHERS,
    CHILDREN,
    SIBLINGS,
    UNKNOWN_ROLE_CODES,
}

/** Availability outcome of one (owner, source, slot) read. */
enum class FamilyCoverageStatus {
    PRESENT,
    EMPTY,
    UNAVAILABLE,
}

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
