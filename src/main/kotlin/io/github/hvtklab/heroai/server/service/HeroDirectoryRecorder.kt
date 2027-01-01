package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CuratedGenealogyCatalogue
import io.github.hvtklab.heroai.server.infra.database.dao.HeroDirectoryDao
import io.github.hvtklab.heroai.server.infra.database.entity.HeroDirectoryEntity

/**
 * Diff-only recorder for [HeroDirectoryDao].
 *
 * Writes only new or changed `(name, status)` transitions at `event.date.gameDay` so unchanged
 * ticks incur zero database writes while campaign rewinds restore exact earlier states.
 */
internal object HeroDirectoryRecorder {
    suspend fun record(
        dao: HeroDirectoryDao,
        campaignKey: String,
        event: DayTickEvent,
    ): Int {
        val day = event.date.gameDay
        val existing = dao.findLatestAt(campaignKey, day).associateBy { it.heroId }
        val desired = linkedMapOf<String, Pair<String, LookupPartnerStatus>>()

        val liveIds = hashSetOf<String>()
        for (hero in event.heroes) {
            val id = hero.heroId.value.trim()
            if (id.isEmpty() || CuratedGenealogyCatalogue.isPlaceholderId(id)) continue
            liveIds += id
            val name = hero.name.trim().ifEmpty { existing[id]?.name ?: id }
            desired[id] = name to LookupPartnerStatus.ACTIVE
        }

        val referencedNames = event.referencedHeroNames.orEmpty()
            .entries
            .associate { (k, v) -> k.value.trim() to v.trim() }

        val deceasedIds = event.deceasedHeroIds.orEmpty()
            .mapTo(hashSetOf()) { it.value.trim() }

        for (id in deceasedIds) {
            if (id.isEmpty() || id in liveIds || CuratedGenealogyCatalogue.isPlaceholderId(id)) continue
            val name = referencedNames[id]?.takeIf { it.isNotEmpty() }
                ?: existing[id]?.name
                ?: id
            desired[id] = name to LookupPartnerStatus.DECEASED
        }

        for ((id, rawName) in referencedNames) {
            if (id.isEmpty() || id in desired || CuratedGenealogyCatalogue.isPlaceholderId(id)) continue
            val name = rawName.ifEmpty { existing[id]?.name ?: id }
            val prior = existing[id]
            // Preserve confirmed DECEASED when deceasedHeroIds was unavailable (`null`) on this tick.
            val status = if (event.deceasedHeroIds == null && prior?.status == LookupPartnerStatus.DECEASED) {
                LookupPartnerStatus.DECEASED
            } else {
                LookupPartnerStatus.NOT_IN_PLAY
            }
            desired[id] = name to status
        }

        // If a hero left the live roster on a non-empty tick without appearing in deceased/referenced,
        // transition them to NOT_IN_PLAY while preserving their known display name.
        if (liveIds.isNotEmpty()) {
            for ((id, prev) in existing) {
                if (id !in desired && prev.status == LookupPartnerStatus.ACTIVE) {
                    desired[id] = prev.name to LookupPartnerStatus.NOT_IN_PLAY
                }
            }
        }

        val toInsert = mutableListOf<HeroDirectoryEntity>()
        for ((id, pair) in desired) {
            val (name, status) = pair
            val prev = existing[id]
            if (prev == null || prev.name != name || prev.status != status) {
                toInsert += HeroDirectoryEntity(
                    campaignKey = campaignKey,
                    heroId = id,
                    name = name,
                    status = status,
                    observedDay = day,
                )
            }
        }

        if (toInsert.isNotEmpty()) {
            dao.insertAll(toInsert)
        }
        return toInsert.size
    }
}
