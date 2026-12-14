package io.github.hvtklab.heroai.server.domain.social.compatibility

data class DynamicCompatibility(
    val battle: Int = 0,
    val social: Int = 0,
) {
    val total: Int
        get() = battle + social

    fun addBattle(delta: Int): DynamicCompatibility = copy(
        battle = (battle + delta).coerceIn(MIN_BATTLE, MAX_BATTLE),
    )

    fun addSocial(delta: Int): DynamicCompatibility = copy(
        social = (social + delta).coerceIn(MIN_SOCIAL, MAX_SOCIAL),
    )

    companion object {
        const val MIN_BATTLE = 0
        const val MAX_BATTLE = 18
        const val MIN_SOCIAL = -10
        const val MAX_SOCIAL = 6
    }
}
