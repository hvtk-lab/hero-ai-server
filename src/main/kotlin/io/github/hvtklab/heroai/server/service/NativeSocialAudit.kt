package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.model.RelationType
import io.github.hvtklab.heroai.server.logging.DiagLog

/** The beta consumes the optional sources here. Gameplay only sees legacy inputs. */
internal fun DayTickEvent.auditNativeSocial(playerId: HeroId, report: (String) -> Unit): DayTickEvent {
    if (referencedHeroNames == null && heroes.none { it.nativeSocial != null }) return this

    val byId = heroes.associateBy { it.heroId }
    var playerRows = 0
    var unexpectedPlayerRows = 0
    var typeDifferences = 0
    var totalDifferences = 0
    var levelMaps = 0
    var emptyLevels = 0
    var oneWayLevels = 0
    val playerCodes = sortedMapOf<Int, Int>()
    val outgoingCodes = sortedMapOf<Int, Int>()
    val negativeOutgoingLevels = sortedMapOf<String, Int>()
    val stageCodes = sortedMapOf<Int, Int>()
    val swornStages = sortedMapOf<String, Int>()
    var specialMaps = 0
    var emptySpecial = 0
    val legacy = heroes.map { hero ->
        val social = hero.nativeSocial ?: return@map hero
        social.playerRelationship?.let { pair ->
            if (hero.heroId == playerId) {
                unexpectedPlayerRows++
            } else {
                playerRows++
                if (pair.type == RelationType.SWORN_BOND) {
                    pair.stage.stage?.let { swornStages.merge(it.name, 1, Int::plus) }
                }
                if (pair.type != hero.playerRelation) typeDifferences++
                pair.level.unknownCode?.let { playerCodes.merge(it, 1, Int::plus) }
                pair.stage.unknownCode?.let { stageCodes.merge(it, 1, Int::plus) }
                val m = pair.metrics
                if (pair.total.toLong() != m.favor.toLong() + m.respect + m.gratitude + m.approval) totalDifferences++
            }
        }
        social.outgoingLevels?.let { levels ->
            levelMaps++
            if (levels.isEmpty()) emptyLevels++
            for ((partner, level) in levels) {
                level.unknownCode?.let { outgoingCodes.merge(it, 1, Int::plus) }
                level.level?.takeIf { it.tier < 0 }?.let { negativeOutgoingLevels.merge(it.name, 1, Int::plus) }
                val reverse = byId[partner]?.nativeSocial?.outgoingLevels ?: continue
                if (hero.heroId !in reverse) oneWayLevels++
            }
        }
        social.specialRelations?.let {
            specialMaps++
            if (it.isEmpty()) emptySpecial++
        }
        hero.copy(nativeSocial = null)
    }
    report(
        DiagLog.line(
            "native_social_audit",
            "gameDay" to date.gameDay,
            "heroes" to heroes.size,
            "npcRows" to heroes.count { it.heroId != playerId },
            "playerObservations" to playerRows,
            "playerSwornStages" to swornStages.histogram(),
            "unexpectedSelfObservations" to unexpectedPlayerRows,
            "legacyTypeDifferences" to typeDifferences,
            "totalVsSumDifferences" to totalDifferences,
            "levelMaps" to levelMaps,
            "emptyLevelMaps" to emptyLevels,
            "oneWayLevels" to oneWayLevels,
            "unknownLevels" to playerCodes.values.sum() + outgoingCodes.values.sum(),
            "unknownPlayerLevelCodes" to playerCodes.histogram(),
            "unknownOutgoingLevelCodes" to outgoingCodes.histogram(),
            "negativeOutgoingLevels" to negativeOutgoingLevels.histogram(),
            "unknownStages" to stageCodes.values.sum(),
            "unknownStageCodes" to stageCodes.histogram(),
            "specialMaps" to specialMaps,
            "emptySpecialMaps" to emptySpecial,
            "referencedNames" to referencedHeroNames?.size,
        ),
    )
    return copy(heroes = legacy, referencedHeroNames = null)
}

private fun <K> Map<K, Int>.histogram(): String =
    entries.joinToString(",", "[", "]", limit = 16) { (code, count) -> "$code:$count" }
