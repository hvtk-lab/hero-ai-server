package io.github.hvtklab.heroai.server.domain.social.feature.interaction

import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.social.journal.SocialReasonDto
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.social.model.Relationship

data class SocialInteractionOutcome(
    val updated: Relationship,
    val delta: RelationMetrics,
    val kind: SocialInteractionKind,
    val memoryCategory: MemoryCategory,
    val memoryContent: LocalizedText,
    val cityId: CityId?,
    val commands: List<ServerCommand>,
    val primaryReasonCode: MemoryReasonCode? = null,
    val reasonDetails: List<SocialReasonDto> = emptyList(),
)
