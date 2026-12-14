package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility

data class Relationship(
    val pair: HeroPair,
    val type: HeroRelationType = HeroRelationType.STRANGER,
    val metrics: RelationMetrics = RelationMetrics(),
    val compatibility: DynamicCompatibility = DynamicCompatibility(),
    val lastInteractionDay: Int = 0,
    val cooldownUntilMonthIndex: Int = 0,
)
