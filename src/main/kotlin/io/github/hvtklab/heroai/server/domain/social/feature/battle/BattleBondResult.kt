package io.github.hvtklab.heroai.server.domain.social.feature.battle

import io.github.hvtklab.heroai.contract.bridge.command.ServerCommand
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.id.HeroId

data class BattleBondResult(
    val commands: List<ServerCommand> = emptyList(),
    val pairDeltas: Map<HeroPair, RelationMetrics> = emptyMap(),
    val dynamicCompatDelta: Int = 0,
    val memoryContent: LocalizedText? = null,
    val participantIds: List<HeroId> = emptyList(),
)
