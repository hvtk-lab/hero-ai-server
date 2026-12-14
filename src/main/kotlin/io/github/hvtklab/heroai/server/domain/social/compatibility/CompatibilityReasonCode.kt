package io.github.hvtklab.heroai.server.domain.social.compatibility

enum class CompatibilityReasonCode(
    val delta: Int,
) {
    COMPLEMENTARY_TRACK(18),
    SAME_TRACK(12),
    SAME_BRANCH(6),
    TIER_GAP_MODERATE(-6),
    TIER_GAP_LARGE(-14),
    SHARED_HOBBY(6),
    WINE_CLASH(-12),
    MUTUAL_PRIDE(-10),
    JEALOUS_OF_HIGHER_TIER(-10),
    INDIFFERENT_TEMPERAMENT(-4),
    SAME_FACTION(10),
}
