package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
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
    var unknownLevels = 0
    var unknownStages = 0
    var specialMaps = 0
    var emptySpecial = 0
    val legacy = heroes.map { hero ->
        val social = hero.nativeSocial ?: return@map hero
        social.playerRelationship?.let { pair ->
            if (hero.heroId == playerId) {
                unexpectedPlayerRows++
            } else {
                playerRows++
                if (pair.type != hero.playerRelation) typeDifferences++
                if (pair.level.unknownCode != null) unknownLevels++
                if (pair.stage.unknownCode != null) unknownStages++
                val m = pair.metrics
                if (pair.total.toLong() != m.favor.toLong() + m.respect + m.gratitude + m.approval) totalDifferences++
            }
        }
        social.outgoingLevels?.let { levels ->
            levelMaps++
            if (levels.isEmpty()) emptyLevels++
            for ((partner, level) in levels) {
                if (level.unknownCode != null) unknownLevels++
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
            "unexpectedSelfObservations" to unexpectedPlayerRows,
            "legacyTypeDifferences" to typeDifferences,
            "totalVsSumDifferences" to totalDifferences,
            "levelMaps" to levelMaps,
            "emptyLevelMaps" to emptyLevels,
            "oneWayLevels" to oneWayLevels,
            "unknownLevels" to unknownLevels,
            "unknownStages" to unknownStages,
            "specialMaps" to specialMaps,
            "emptySpecialMaps" to emptySpecial,
            "referencedNames" to referencedHeroNames?.size,
        ),
    )
    return copy(heroes = legacy, referencedHeroNames = null)
}
