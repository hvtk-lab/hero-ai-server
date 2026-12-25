package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.model.defaultStage
import kotlin.math.roundToInt

internal object MarriageHandler : RomanceHandler(SpecialRelationType.SPOUSE) {
    override fun eligible(points: Int, compatibility: Int) =
        BondRules.MARRIAGE_NPC.isMet(points, compatibility)

    override fun eligibleForPlayer(points: Int, compatibility: Int) =
        BondRules.MARRIAGE_PLAYER.isMet(points, compatibility)

    override fun chance(points: Int, compatibility: Int, charmRatio: Double) =
        (100.0 * (points + compatibility * 10.0 - 1300.0) / 300.0 * charmRatio).roundToInt().coerceIn(0, 100)

    override fun updatedStance(stance: DirectionalStance): DirectionalStance {
        val deficit = (BondRules.MILESTONE_POINTS - stance.total).coerceAtLeast(0)
        return DirectionalStance(
            metrics = stance.metrics.copy(favor = stance.metrics.favor + deficit),
            stage = SpecialRelationType.SPOUSE.defaultStage(),
        )
    }
}
