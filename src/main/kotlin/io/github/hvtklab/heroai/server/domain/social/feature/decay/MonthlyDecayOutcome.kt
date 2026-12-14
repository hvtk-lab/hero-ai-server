package io.github.hvtklab.heroai.server.domain.social.feature.decay

import io.github.hvtklab.heroai.contract.bridge.command.ServerCommand
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.server.domain.social.model.Relationship

data class MonthlyDecayOutcome(
    val updated: Relationship,
    val delta: RelationMetrics,
    val commands: List<ServerCommand>,
)
