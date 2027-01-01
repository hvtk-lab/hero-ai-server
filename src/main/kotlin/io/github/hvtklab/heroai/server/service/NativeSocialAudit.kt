package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.model.RelationPath
import io.github.hvtklab.heroai.server.logging.DiagLog

/** Logs structured telemetry for nativeSocial observations without stripping them. */
internal fun DayTickEvent.reportNativeSocialObservations(playerId: HeroId, report: (String) -> Unit): DayTickEvent {
    if (referencedHeroNames == null && heroes.none { it.nativeSocial != null }) return this

    val byId = heroes.associateBy { it.heroId }
    var playerRows = 0
    var unexpectedPlayerRows = 0
    var totalDifferences = 0
    var levelMaps = 0
    var emptyLevels = 0
    var oneWayLevels = 0
    val playerCodes = sortedMapOf<Int, Int>()
    val outgoingCodes = sortedMapOf<Int, Int>()
    val negativeOutgoingLevels = sortedMapOf<String, Int>()
    val stageCodes = sortedMapOf<Int, Int>()
    val swornStages = sortedMapOf<String, Int>()
    var bondSnapshots = 0
    var emptyBondSnapshots = 0
    for (hero in heroes) {
        val social = hero.nativeSocial ?: continue
        social.playerRelationship?.let { pair ->
            if (hero.heroId == playerId) {
                unexpectedPlayerRows++
            } else {
                playerRows++
                pair.stage.stage?.takeIf { it.path == RelationPath.SWORN_BROTHERHOOD }?.let {
                    swornStages.merge(it.name, 1, Int::plus)
                }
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
        social.bonds?.let { bonds ->
            bondSnapshots++
            val allEmpty = bonds.sworn?.isEmpty() == true &&
                bonds.romance?.isEmpty() == true &&
                bonds.unclassifiedRomance.isNullOrEmpty() &&
                bonds.spouse?.isEmpty() == true
            if (allEmpty) emptyBondSnapshots++
        }
    }
    report(
        DiagLog.line(
            "native_social_observations",
            "gameDay" to date.gameDay,
            "heroes" to heroes.size,
            "npcRows" to heroes.count { it.heroId != playerId },
            "playerObservations" to playerRows,
            "playerSwornStages" to swornStages.histogram(),
            "unexpectedSelfObservations" to unexpectedPlayerRows,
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
            "bondSnapshots" to bondSnapshots,
            "emptyBondSnapshots" to emptyBondSnapshots,
            "referencedNames" to referencedHeroNames?.size,
        ),
    )
    return this
}

private fun <K> Map<K, Int>.histogram(): String =
    entries.joinToString(",", "[", "]", limit = 16) { (code, count) -> "$code:$count" }
