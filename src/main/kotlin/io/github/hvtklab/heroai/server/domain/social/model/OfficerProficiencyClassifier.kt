package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot

object OfficerProficiencyClassifier {
    private val statThresholds = intArrayOf(40, 55, 70, 85)
    private const val MERIT_PER_TIER = 7_000
    private const val MAX_TIER = 5

    fun classify(hero: HeroSnapshot): OfficerProfile {
        val stats = hero.stats
        val (track, mainStat) = if (!hero.isCivil) {
            when {
                stats.valor >= stats.leadership && stats.valor >= stats.will ->
                    OfficerTrack.VANGUARD to stats.valor

                stats.leadership >= stats.will ->
                    OfficerTrack.COMMANDER to stats.leadership

                else ->
                    OfficerTrack.DEFENDER to (stats.leadership + stats.will) / 2
            }
        } else {
            when {
                stats.politics >= stats.intelligence && stats.politics >= stats.charm ->
                    OfficerTrack.ADMINISTRATOR to stats.politics

                stats.charm >= stats.intelligence ->
                    OfficerTrack.DIPLOMAT to stats.charm

                else ->
                    OfficerTrack.STRATEGIST to stats.intelligence
            }
        }

        val statTier = statThresholds.count { mainStat >= it }
        val meritTier = (hero.merit.coerceAtLeast(0) / MERIT_PER_TIER).coerceIn(0, MAX_TIER)

        return OfficerProfile(
            track = track,
            tier = maxOf(statTier, meritTier),
        )
    }
}
