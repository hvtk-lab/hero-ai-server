package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.journal.SocialReasonDto
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.logging.DiagLog
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.slf4j.Logger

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
    val primaryReasonCode: MemoryReasonCode? = null,
    val reasonDetails: List<SocialReasonDto> = emptyList(),
)

data class MonthlyMajorEventsResult(
    val updatedRelationships: List<Relationship> = emptyList(),
    val commands: List<ServerCommand> = emptyList(),
    val pendingChoices: List<PendingChoiceContext> = emptyList(),
    val memories: List<MajorEventMemory> = emptyList(),
)

internal data class MilestoneThreshold(
    val minPoints: Int,
    val minCompat: Int,
) {
    /** Relaxes [minCompat] by 2 per +100 points above [minPoints] (capped at -6, floor 12). */
    fun effectiveMinCompat(points: Int): Int {
        if (points <= minPoints) return minCompat
        val steps = (points - minPoints) / BondRules.POINTS_PER_COMPAT_STEP
        val reduction = (steps * BondRules.COMPAT_REDUCTION_PER_STEP).coerceAtMost(BondRules.MAX_COMPAT_REDUCTION)
        return (minCompat - reduction).coerceAtLeast(BondRules.MIN_COMPAT_FLOOR)
    }

    fun isMet(points: Int, compatibility: Int): Boolean =
        points >= minPoints && compatibility >= effectiveMinCompat(points)
}

internal object BondRules {
    const val CONFESSION_MIN_POINTS = 600
    const val CONFESSION_FAVOR_BONUS = 80
    const val MILESTONE_POINTS = 1100
    const val DIRECT_MARRIAGE_MIN_POINTS = 1150
    const val LOW_CHANCE_JOURNAL_THRESHOLD = 15
    const val BATTLE_BOND_JOURNAL_MIN_COMPAT = 6
    const val POINTS_PER_COMPAT_STEP = 100
    const val COMPAT_REDUCTION_PER_STEP = 2
    const val MAX_COMPAT_REDUCTION = 6
    const val MIN_COMPAT_FLOOR = 12
    const val REJECTION_COOLDOWN_MONTHS = 3
    const val PLAYER_PROPOSAL_COOLDOWN_MONTHS = 6

    private const val PLAYER_POINTS_OFFSET = 100
    private const val PLAYER_COMPAT_OFFSET = 4

    val CONFESSION_NPC = MilestoneThreshold(minPoints = CONFESSION_MIN_POINTS, minCompat = 16)
    val CONFESSION_PLAYER = CONFESSION_NPC.forPlayer()

    val SWORN_NPC = MilestoneThreshold(minPoints = 1000, minCompat = 20)
    val SWORN_PLAYER = SWORN_NPC.forPlayer()

    val MARRIAGE_NPC = MilestoneThreshold(minPoints = 1000, minCompat = 24)
    val MARRIAGE_PLAYER = MARRIAGE_NPC.forPlayer()

    private fun MilestoneThreshold.forPlayer() = MilestoneThreshold(
        minPoints = minPoints + PLAYER_POINTS_OFFSET,
        minCompat = minCompat + PLAYER_COMPAT_OFFSET,
    )
}

/** Ordered output buffers and current relationships for one monthly pass. */
internal class MonthlyRound(
    event: DayTickEvent,
    existingRelationships: Map<HeroPair, Relationship>,
    val playerHeroId: HeroId?,
    activePendingChoices: List<PendingChoiceContext>,
    val nextCommandId: () -> CommandId,
    val log: Logger = DiagLog.social,
    val markedCrushes: Set<HeroId> = emptySet(),
    val severedPairs: Set<HeroPair> = emptySet(),
    val familyEvidence: PreparedFamilyEvidence? = null,
    val audit: (String) -> Unit = log::info,
) {
    val heroes = event.heroes
    val heroById = heroes.associateBy { it.heroId }
    val deceasedHeroIds = event.deceasedHeroIds.orEmpty()
    val nativeRomancePartnersByHero: Map<HeroId, Set<HeroId>> =
        io.github.hvtklab.heroai.server.domain.social.feature.milestone.MilestoneEligibility
            .indexNativeRomancePartners(heroes, deceasedHeroIds)
    val working = existingRelationships.toMutableMap()
    val modifiedPairs = linkedSetOf<HeroPair>()
    val commands = mutableListOf<ServerCommand>()
    val pendingChoices = mutableListOf<PendingChoiceContext>()
    val memories = mutableListOf<MajorEventMemory>()
    val gameDay = event.date.gameDay
    val currentMonthIndex = event.date.inWholeMonths
    val playerHero = playerHeroId?.let { heroById[it] }

    val pendingProposalNpcs = activePendingChoices
        .filterIsInstance<PendingChoiceContext.Proposal>()
        .mapTo(hashSetOf()) { it.npcId }
    val pendingRivalPairs = activePendingChoices
        .filterIsInstance<PendingChoiceContext.LoveRival>()
        .mapTo(hashSetOf()) { it.suitorId to it.crushId }

}

data class PlayerDecisionResult(
    val updatedRelationships: List<Relationship> = emptyList(),
    val commands: List<ServerCommand> = emptyList(),
    val memories: List<MajorEventMemory> = emptyList(),
    val resolved: Boolean = true,
    val withdrawn: Boolean = false,
)
