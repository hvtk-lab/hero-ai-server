package io.github.hvtklab.heroai.server.domain.social.model

/** Lifecycle status of a directed special relation (bond or blood kinship). */
enum class SpecialRelationStatus {
    ACTIVE,
    ENDED,
}

/** Reason a directed bond ended; distinct from `is_reverted` (which is reserved for save-load session rewind). */
enum class SpecialRelationEndReason {
    PARTNER_DIED,
    DIVORCED,
    SUPERSEDED,
    REVOKED_KINSHIP,
}

/** Provenance of a directed special-relation record. */
enum class SpecialRelationSource {
    NATIVE,
    SIMULATION,
}
