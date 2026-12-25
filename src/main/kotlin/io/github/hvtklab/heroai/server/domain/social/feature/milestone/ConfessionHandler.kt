package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.server.domain.social.model.RelationType
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.math.roundToInt

internal object ConfessionHandler : RomanceHandler(RelationType.LOVER) {
    override fun eligible(points: Int, compatibility: Int) =
        BondRules.CONFESSION_NPC.isMet(points, compatibility)

    override fun eligibleForPlayer(points: Int, compatibility: Int) =
        BondRules.CONFESSION_PLAYER.isMet(points, compatibility)

    override fun chance(points: Int, compatibility: Int, charmRatio: Double) =
        (100.0 * (points + compatibility * 8.0 - 900.0) / 500.0 * charmRatio).roundToInt().coerceIn(0, 100)

    override fun metrics(relationship: Relationship) =
        relationship.metrics.copy(favor = relationship.metrics.favor + BondRules.CONFESSION_FAVOR_BONUS)
}
