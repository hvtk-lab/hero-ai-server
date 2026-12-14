package io.github.hvtklab.heroai.server.domain.social.model

data class OfficerProfile(
    val track: OfficerTrack,
    val tier: Int,
) {
    init {
        require(tier in 0..5) { "Officer tier must be in 0..5, got $tier" }
    }
}
