package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.server.domain.social.model.RelationType
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.math.roundToInt

internal object MarriageHandler : RomanceHandler(RelationType.SPOUSE) {
    override fun eligible(points: Int, compatibility: Int) =
        BondRules.MARRIAGE_NPC.isMet(points, compatibility)

    override fun eligibleForPlayer(points: Int, compatibility: Int) =
        BondRules.MARRIAGE_PLAYER.isMet(points, compatibility)

    override fun chance(points: Int, compatibility: Int, charmRatio: Double) =
        (100.0 * (points + compatibility * 10.0 - 1300.0) / 300.0 * charmRatio).roundToInt().coerceIn(0, 100)

    override fun metrics(relationship: Relationship): RelationMetrics {
        val deficit = BondRules.MILESTONE_POINTS - relationship.metrics.total
        return if (deficit > 0) relationship.metrics.copy(favor = relationship.metrics.favor + deficit)
        else relationship.metrics
    }
}
