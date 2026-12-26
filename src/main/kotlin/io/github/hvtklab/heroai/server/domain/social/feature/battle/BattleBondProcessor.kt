package io.github.hvtklab.heroai.server.domain.social.feature.battle

import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.NotificationImportance
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.common.i18n.CityParam
import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.i18n.TextParam
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.BattleEndedEvent
import io.github.hvtklab.heroai.contract.event.BattleSide
import io.github.hvtklab.heroai.contract.social.journal.ReasonCode
import io.github.hvtklab.heroai.contract.social.journal.SocialReasonDto
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.memory.journalDetail
import io.github.hvtklab.heroai.server.domain.social.model.JournalMessages
import kotlin.random.Random
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
class BattleBondProcessor(
    private val random: Random = Random.Default,
    private val nextCommandId: () -> CommandId = { CommandId("cmd-${Uuid.generateV7()}") },
) {
    /**
     * Computes battle bond metric deltas and dynamic compatibility for all C(U, 2) same-side comrade pairs.
     * Supports both structured multi-side battles (`event.sides`) and legacy single-side events.
     */
    fun process(
        event: BattleEndedEvent,
        playerHeroId: HeroId? = null,
        heroNames: Map<String, String> = emptyMap(),
    ): BattleBondResult {
        if (!event.sides.isNullOrEmpty()) {
            return processStructured(event, playerHeroId, heroNames)
        }
        return processLegacySingleSide(event, playerHeroId)
    }

    private fun processStructured(
        event: BattleEndedEvent,
        playerHeroId: HeroId?,
        heroNames: Map<String, String>,
    ): BattleBondResult {
        val cleanedSides = event.sides.orEmpty().map { side ->
            side.copy(participantIds = side.participantIds.distinct())
        }
        val allParticipants = cleanedSides.flatMap { it.participantIds }.distinct()
        if (allParticipants.size < 2) {
            return BattleBondResult()
        }

        val commands = mutableListOf<ServerCommand>()
        val pairDeltas = mutableMapOf<HeroPair, RelationMetrics>()
        val pairCompatDeltas = mutableMapOf<HeroPair, Int>()

        for (side in cleanedSides) {
            if (side.participantIds.size < 2) continue
            computeComradePairs(
                participants = side.participantIds,
                won = side.won,
                event = event,
                playerHeroId = playerHeroId,
                commands = commands,
                pairDeltas = pairDeltas,
                pairCompatDeltas = pairCompatDeltas,
            )
        }

        val winnerSide = cleanedSides.firstOrNull { it.won }
        val loserSide = cleanedSides.firstOrNull { !it.won }
        val winnerFaction = winnerSide?.factionId?.value?.takeIf { it.isNotBlank() }?.let { fid ->
            HeroParam(HeroId(fid), heroNames[fid] ?: fid)
        }
        val loserFaction = loserSide?.factionId?.value?.takeIf { it.isNotBlank() }?.let { fid ->
            HeroParam(HeroId(fid), heroNames[fid] ?: fid)
        }

        val details = buildList {
            winnerSide?.let { side ->
                buildSideDetail("VICTORS", side, heroNames)?.let(::add)
            }
            loserSide?.let { side ->
                buildSideDetail("DEFEATED", side, heroNames)?.let(::add)
            }
        }

        val defaultCompat = when {
            winnerSide != null && winnerSide.participantIds.size >= 2 -> WON_DYNAMIC_COMPAT
            loserSide != null && loserSide.participantIds.size >= 2 -> LOST_DYNAMIC_COMPAT
            else -> 0
        }

        return BattleBondResult(
            commands = commands,
            pairDeltas = pairDeltas,
            pairCompatDeltas = pairCompatDeltas,
            dynamicCompatDelta = defaultCompat,
            memoryContent = JournalMessages.battleSummary(
                battleName = event.battleName,
                cityId = event.cityId,
                cityName = event.cityName,
                winnerFaction = winnerFaction,
                loserFaction = loserFaction,
            ),
            participantIds = allParticipants,
            primaryReasonCode = MemoryReasonCode.BATTLE_COMRADE,
            reasonDetails = details,
        )
    }

    private fun processLegacySingleSide(
        event: BattleEndedEvent,
        playerHeroId: HeroId?,
    ): BattleBondResult {
        val participants = event.participantIds.distinct()
        if (participants.size < 2) {
            return BattleBondResult()
        }

        val commands = mutableListOf<ServerCommand>()
        val pairDeltas = mutableMapOf<HeroPair, RelationMetrics>()
        val pairCompatDeltas = mutableMapOf<HeroPair, Int>()

        computeComradePairs(
            participants = participants,
            won = event.won,
            event = event,
            playerHeroId = playerHeroId,
            commands = commands,
            pairDeltas = pairDeltas,
            pairCompatDeltas = pairCompatDeltas,
        )

        val dynamicCompatDelta = if (event.won) WON_DYNAMIC_COMPAT else LOST_DYNAMIC_COMPAT
        return BattleBondResult(
            commands = commands,
            pairDeltas = pairDeltas,
            pairCompatDeltas = pairCompatDeltas,
            dynamicCompatDelta = dynamicCompatDelta,
            memoryContent = JournalMessages.battle(
                won = event.won,
                heroCount = participants.size,
                cityId = event.cityId,
                cityName = event.cityName,
            ),
            participantIds = participants,
            primaryReasonCode = MemoryReasonCode.BATTLE_COMRADE,
            reasonDetails = listOfNotNull(
                journalDetail("OUTCOME", if (event.won) "won" else "lost"),
                journalDetail("ALLIES", participants.size),
                journalDetail("COMPAT", "+$dynamicCompatDelta"),
                event.cityName.takeIf { it.isNotBlank() }?.let { journalDetail("CITY", it) },
            ),
        )
    }

    private fun computeComradePairs(
        participants: List<HeroId>,
        won: Boolean,
        event: BattleEndedEvent,
        playerHeroId: HeroId?,
        commands: MutableList<ServerCommand>,
        pairDeltas: MutableMap<HeroPair, RelationMetrics>,
        pairCompatDeltas: MutableMap<HeroPair, Int>,
    ) {
        val compatDelta = if (won) WON_DYNAMIC_COMPAT else LOST_DYNAMIC_COMPAT
        for (i in 0 until participants.lastIndex) {
            for (j in i + 1 until participants.size) {
                val pair = HeroPair.of(participants[i], participants[j])
                val delta = if (won) {
                    RelationMetrics(
                        favor = random.nextInt(4, 9),
                        respect = random.nextInt(2, 6),
                        gratitude = random.nextInt(1, 5),
                        approval = random.nextInt(1, 4),
                    )
                } else {
                    RelationMetrics(
                        favor = random.nextInt(1, 4),
                        respect = 0,
                        gratitude = random.nextInt(1, 3),
                        approval = 0,
                    )
                }
                if (playerHeroId != null && (pair.heroA == playerHeroId || pair.heroB == playerHeroId)) {
                    commands += AdjustRelationMetricsCommand(
                        commandId = nextCommandId(),
                        pair = pair,
                        delta = delta,
                    )
                }
                pairDeltas[pair] = delta
                pairCompatDeltas[pair] = compatDelta
            }
        }

        if (playerHeroId != null && playerHeroId in participants) {
            val partner = participants.first { it != playerHeroId }
            val locationLabel = event.battleName?.takeIf { it.isNotBlank() } ?: event.cityName
            commands += ShowNotificationCommand(
                commandId = nextCommandId(),
                title = LocalizedText(
                    templateKey = if (won) "battle.bond.won.title" else "battle.bond.lost.title",
                    fallbackText = if (won) "Victory Bond" else "Shared Hardship",
                ),
                message = LocalizedText(
                    templateKey = if (won) "battle.bond.won.body" else "battle.bond.lost.body",
                    params = mapOf(
                        "city" to (
                            event.cityId?.let { CityParam(it, event.cityName) }
                                ?: TextParam(locationLabel)
                            ),
                    ),
                    fallbackText = if (won) {
                        "Fought together and won at $locationLabel."
                    } else {
                        "Endured defeat together at $locationLabel."
                    },
                ),
                importance = NotificationImportance.DEFAULT,
                subjectHeroId = partner,
            )
        }
    }

    private fun buildSideDetail(
        code: String,
        side: BattleSide,
        heroNames: Map<String, String>,
    ): SocialReasonDto? {
        val ids = side.participantIds.map { it.value }
        val names = ids.joinToString(", ") { heroNames[it] ?: it }
        val troops = if (side.initialTroops != null && side.remainingTroops != null) {
            "${side.initialTroops}->${side.remainingTroops}"
        } else {
            null
        }
        if (ids.isEmpty() && troops == null) return null
        val params = buildMap {
            if (names.isNotEmpty()) put("value", names)
            if (ids.isNotEmpty()) put("ids", ids.joinToString(","))
            if (troops != null) put("troops", troops)
        }
        return SocialReasonDto(code = ReasonCode(code), params = params)
    }

    companion object {
        const val WON_DYNAMIC_COMPAT = 3
        const val LOST_DYNAMIC_COMPAT = 1
    }
}
