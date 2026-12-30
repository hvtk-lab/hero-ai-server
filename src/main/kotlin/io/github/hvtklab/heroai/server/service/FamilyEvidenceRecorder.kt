package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.server.infra.database.dao.FamilyEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEntity

/** Called inside the batch transaction. The compatibility role and player stage are never evidence here. */
internal suspend fun FamilyEvidenceDao.recordFamilyEvidence(campaignKey: String, tick: DayTickEvent) {
    if (tick.heroes.isEmpty()) return
    val day = tick.date.gameDay
    val previous = latestAt(campaignKey, day).associateBy { it.ownerId }.toMutableMap()
    val changes = mutableListOf<FamilyEvidenceEntity>()
    for (hero in tick.heroes) {
        val owner = hero.heroId.value
        val scenario = hero.nativeSocial?.scenarioFamily?.canonicalJson()
        val live = hero.nativeSocial?.liveFamily?.canonicalJson()
        val prior = previous[owner]
        if (prior?.scenarioJson == scenario && prior?.liveJson == live) continue

        // A legacy or failed read after a known source records a gap. A missing owner says nothing.
        val row = FamilyEvidenceEntity(
            campaignKey = campaignKey, ownerId = owner, observedDay = day,
            scenarioJson = scenario, liveJson = live,
        )
        previous[owner] = row
        changes += row
    }
    if (changes.isNotEmpty()) insertAll(changes)
}

private val byId = compareBy<HeroId> { it.value }

// Different dictionary enumeration orders must not create observations.
private fun NativeFamilySnapshot.canonicalJson(): String? {
    if (fathers == null && mothers == null && children == null && siblings == null && unknownRoleCodes == null) {
        return null
    }
    return ContractJson.encodeToString(
        copy(
            fathers = fathers?.toSortedSet(byId),
            mothers = mothers?.toSortedSet(byId),
            children = children?.toSortedSet(byId),
            siblings = siblings?.toSortedMap(byId),
            unknownRoleCodes = unknownRoleCodes?.toSortedMap(byId),
        ),
    )
}
