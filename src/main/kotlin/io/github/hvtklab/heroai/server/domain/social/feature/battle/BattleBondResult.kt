package io.github.hvtklab.heroai.server.domain.social.feature.battle

import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.social.journal.SocialReasonDto
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode

data class BattleBondResult(
    val commands: List<ServerCommand> = emptyList(),
    val pairDeltas: Map<HeroPair, RelationMetrics> = emptyMap(),
    val pairCompatDeltas: Map<HeroPair, Int> = emptyMap(),
    val dynamicCompatDelta: Int = 0,
    val memoryContent: LocalizedText? = null,
    val participantIds: List<HeroId> = emptyList(),
    val primaryReasonCode: MemoryReasonCode? = null,
    val reasonDetails: List<SocialReasonDto> = emptyList(),
)
