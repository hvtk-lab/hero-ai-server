package io.github.hvtklab.heroai.server.domain.social.compatibility

import io.github.hvtklab.heroai.server.domain.social.model.CompatibilityScores

typealias DynamicCompatibility = CompatibilityScores

fun DynamicCompatibility.addBattle(delta: Int): DynamicCompatibility = copy(
    battle = (battle + delta).coerceIn(DynamicCompatibility.MIN_BATTLE, DynamicCompatibility.MAX_BATTLE),
)

fun DynamicCompatibility.addSocial(delta: Int): DynamicCompatibility = copy(
    social = (social + delta).coerceIn(DynamicCompatibility.MIN_SOCIAL, DynamicCompatibility.MAX_SOCIAL),
)
