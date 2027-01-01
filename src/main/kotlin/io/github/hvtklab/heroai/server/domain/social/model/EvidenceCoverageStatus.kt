package io.github.hvtklab.heroai.server.domain.social.model

/** Shared availability outcome for Family, Organization, and Bond evidence slots (`#81`, D19). */
enum class EvidenceCoverageStatus {
    PRESENT,
    EMPTY,
    UNAVAILABLE,
}
