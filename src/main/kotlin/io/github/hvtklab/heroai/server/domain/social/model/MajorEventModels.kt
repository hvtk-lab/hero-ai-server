package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.bridge.command.ServerCommand
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class ProposalKind {
    SWORN,
    CONFESS,
    MARRY,
}

@Serializable
enum class RivalContestMode {
    DEBATE,
    DUEL,
    ARMY,
}

data class RivalContestEvaluation(
    val mode: RivalContestMode,
    val modeLabel: String,
    val playerContestScore: Int,
    val suitorContestScore: Int,
)

@Serializable
sealed interface PendingChoiceContext {
    val commandId: CommandId

    @Serializable
    @SerialName("proposal")
    data class Proposal(
        override val commandId: CommandId,
        val kind: ProposalKind,
        val npcId: HeroId,
        val npcName: String,
        val cityId: CityId? = null,
        val cityName: String = "",
        val effectivePoints: Int,
        val totalCompat: Int,
    ) : PendingChoiceContext

    @Serializable
    @SerialName("love_rival")
    data class LoveRival(
        override val commandId: CommandId,
        val suitorId: HeroId,
        val suitorName: String,
        val crushId: HeroId,
        val crushName: String,
        val cityId: CityId? = null,
        val cityName: String = "",
        val isMarriage: Boolean,
        val pairPoints: Int,
        val totalCompat: Int,
        val contestMode: RivalContestMode,
        val contestModeLabel: String,
        val playerContestScore: Int,
        val suitorContestScore: Int,
        val playerBaseCompat: Int,
        val playerCrushFavor: Int,
    ) : PendingChoiceContext
}

data class MajorEventMemory(
    val category: MemoryCategory,
    val content: LocalizedText,
    val cityId: CityId?,
    val participantIds: List<HeroId>,
)

data class MonthlyMajorEventsResult(
    val updatedRelationships: List<Relationship> = emptyList(),
    val commands: List<ServerCommand> = emptyList(),
    val pendingChoices: List<PendingChoiceContext> = emptyList(),
    val memories: List<MajorEventMemory> = emptyList(),
)
