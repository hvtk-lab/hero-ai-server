package io.github.hvtklab.heroai.server.domain.social.compatibility

data class CompatibilityReason(
    val code: CompatibilityReasonCode,
    val delta: Int = code.delta,
    val detail: String? = null,
)
