package io.github.hvtklab.heroai.server.domain.social.feature.battle

import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.NotificationImportance
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.event.BattleEndedEvent
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.common.i18n.CityParam
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.i18n.TextParam
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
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
     * Computes battle bond metric deltas and dynamic compatibility for all C(U, 2) unordered participant pairs.
     *
     * Complexity: Time `O(P + U^2)`, Space `O(U^2)` where `P = event.participantIds.size` and `U <= P` is unique count.
     */
    fun process(
        event: BattleEndedEvent,
        playerHeroId: HeroId? = null,
    ): BattleBondResult {
        val participants = event.participantIds.distinct()
        if (participants.size < 2) {
            return BattleBondResult()
        }

        val commands = mutableListOf<ServerCommand>()
        val pairDeltas = mutableMapOf<HeroPair, RelationMetrics>()

        for (i in 0 until participants.lastIndex) {
            for (j in i + 1 until participants.size) {
                val pair = HeroPair.of(participants[i], participants[j])
                val favorDelta: Int
                val respectDelta: Int
                val gratitudeDelta: Int
                val approvalDelta: Int

                if (event.won) {
                    favorDelta = random.nextInt(4, 9)
                    respectDelta = random.nextInt(2, 6)
                    gratitudeDelta = random.nextInt(1, 5)
                    approvalDelta = random.nextInt(1, 4)
                } else {
                    favorDelta = random.nextInt(1, 4)
                    respectDelta = 0
                    gratitudeDelta = random.nextInt(1, 3)
                    approvalDelta = 0
                }

                val delta = RelationMetrics(
                    favor = favorDelta,
                    respect = respectDelta,
                    gratitude = gratitudeDelta,
                    approval = approvalDelta,
                )
                if (playerHeroId != null && (pair.heroA == playerHeroId || pair.heroB == playerHeroId)) {
                    commands += AdjustRelationMetricsCommand(
                        commandId = nextCommandId(),
                        pair = pair,
                        delta = delta,
                    )
                }

                pairDeltas[pair] = delta
            }
        }

        if (playerHeroId != null && playerHeroId in participants) {
            val partner = participants.first { it != playerHeroId }
            commands += ShowNotificationCommand(
                commandId = nextCommandId(),
                title = LocalizedText(
                    templateKey = if (event.won) "battle.bond.won.title" else "battle.bond.lost.title",
                    fallbackText = if (event.won) "Victory Bond" else "Shared Hardship",
                ),
                message = LocalizedText(
                    templateKey = if (event.won) "battle.bond.won.body" else "battle.bond.lost.body",
                    params = mapOf(
                        "city" to (
                            event.cityId?.let { CityParam(it, event.cityName) }
                                ?: TextParam(event.cityName)
                            ),
                    ),
                    fallbackText = if (event.won) {
                        "Fought together and won at ${event.cityName}."
                    } else {
                        "Endured defeat together at ${event.cityName}."
                    },
                ),
                importance = NotificationImportance.DEFAULT,
                subjectHeroId = partner,
            )
        }

        val dynamicCompatDelta = if (event.won) WON_DYNAMIC_COMPAT else LOST_DYNAMIC_COMPAT
        return BattleBondResult(
            commands = commands,
            pairDeltas = pairDeltas,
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

    companion object {
        const val WON_DYNAMIC_COMPAT = 3
        const val LOST_DYNAMIC_COMPAT = 1
    }
}
