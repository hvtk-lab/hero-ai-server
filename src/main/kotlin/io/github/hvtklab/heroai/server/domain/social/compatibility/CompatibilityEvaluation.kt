package io.github.hvtklab.heroai.server.domain.social.compatibility

data class CompatibilityEvaluation(
    val score: Int,
    val reasons: List<CompatibilityReason>,
)
