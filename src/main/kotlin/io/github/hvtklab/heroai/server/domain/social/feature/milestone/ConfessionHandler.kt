package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.defaultStage
import kotlin.math.roundToInt

internal object ConfessionHandler : RomanceHandler(SpecialRelationType.BELOVED) {
    override fun eligible(points: Int, compatibility: Int) =
        BondRules.CONFESSION_NPC.isMet(points, compatibility)

    override fun eligibleForPlayer(points: Int, compatibility: Int) =
        BondRules.CONFESSION_PLAYER.isMet(points, compatibility)

    override fun chance(points: Int, compatibility: Int, charmRatio: Double) =
        (100.0 * (points + compatibility * 8.0 - 800.0) / 500.0 * charmRatio).roundToInt().coerceIn(5, 100)

    override fun updatedStance(stance: DirectionalStance) = DirectionalStance(
        metrics = stance.metrics.copy(favor = stance.metrics.favor + BondRules.CONFESSION_FAVOR_BONUS),
        stage = SpecialRelationType.BELOVED.defaultStage(),
    )
}
