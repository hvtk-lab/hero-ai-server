package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CuratedGenealogyCatalogue
import io.github.hvtklab.heroai.server.infra.database.dao.HeroDirectoryDao
import io.github.hvtklab.heroai.server.infra.database.entity.HeroDirectoryEntity

internal data class HeroDirectoryRecordResult(
    val insertedRows: Int,
    val effectiveDeceasedHeroIds: Set<HeroId>?,
    val newlySuppressedCount: Int,
    val retainedSuppressedCount: Int,
    val confirmedActiveFromSuppressedCount: Int,
    val healedStaleDeceasedCount: Int,
    val preBirthCoverageAvailable: Boolean,
) {
    val hasLifecycleSuppressionChange: Boolean
        get() = newlySuppressedCount > 0 || confirmedActiveFromSuppressedCount > 0 || healedStaleDeceasedCount > 0
}

/**
 * Diff-only recorder for [HeroDirectoryDao].
 *
 * Writes only new or changed `(name, status, preBirthDeath)` transitions at `event.date.gameDay`
 * so unchanged ticks incur zero database writes while campaign rewinds restore exact earlier states.
 *
 * Also computes [HeroDirectoryRecordResult.effectiveDeceasedHeroIds] from the same directory read
 * so D23 pre-birth-suppressed IDs are filtered out before simulation and reconciliation consumers.
 */
internal object HeroDirectoryRecorder {
    private data class DesiredEntry(
        val name: String,
        val status: LookupPartnerStatus,
        val preBirthDeath: Boolean,
    )

    suspend fun record(
        dao: HeroDirectoryDao,
        campaignKey: String,
        event: DayTickEvent,
    ): HeroDirectoryRecordResult {
        val day = event.date.gameDay
        val existing = dao.findLatestAt(campaignKey, day).associateBy { it.heroId }
        val desired = linkedMapOf<String, DesiredEntry>()

        var newlySuppressed = 0
        var retainedSuppressed = 0
        var confirmedActiveFromSuppressed = 0
        var healedStaleDeceased = 0

        val liveIds = hashSetOf<String>()
        for (hero in event.heroes) {
            val id = hero.heroId.value.trim()
            if (id.isEmpty() || CuratedGenealogyCatalogue.isPlaceholderId(id)) continue
            liveIds += id
            val prev = existing[id]
            val name = hero.name.trim().ifEmpty { prev?.name ?: id }
            desired[id] = DesiredEntry(name, LookupPartnerStatus.ACTIVE, preBirthDeath = false)
            if (prev?.preBirthDeath == true) {
                confirmedActiveFromSuppressed++
            }
        }

        val referencedNames = event.referencedHeroNames.orEmpty()
            .entries
            .associate { (k, v) -> k.value.trim() to v.trim() }

        val preBirthIds = event.preBirthDeathHeroIds.orEmpty()
            .mapTo(hashSetOf()) { it.value.trim() }

        for (id in preBirthIds) {
            if (id.isEmpty() || id in liveIds || CuratedGenealogyCatalogue.isPlaceholderId(id)) continue
            val prev = existing[id]
            val name = referencedNames[id]?.takeIf { it.isNotEmpty() }
                ?: prev?.name
                ?: id
            desired[id] = DesiredEntry(name, LookupPartnerStatus.NOT_IN_PLAY, preBirthDeath = true)
            if (prev?.preBirthDeath == true) {
                retainedSuppressed++
            } else {
                newlySuppressed++
                if (prev?.status == LookupPartnerStatus.DECEASED) {
                    healedStaleDeceased++
                }
            }
        }

        // Keep existing D23 pre-birth flags active across subsequent ticks (even after birthYear,
        // repeated raw Death, missing names, or unavailable coverage) until genuinely ACTIVE.
        for ((id, prev) in existing) {
            if (prev.preBirthDeath && id !in desired) {
                val name = referencedNames[id]?.takeIf { it.isNotEmpty() } ?: prev.name
                desired[id] = DesiredEntry(name, LookupPartnerStatus.NOT_IN_PLAY, preBirthDeath = true)
                retainedSuppressed++
            }
        }

        val deceasedIds = event.deceasedHeroIds.orEmpty()
            .mapTo(hashSetOf()) { it.value.trim() }

        for (id in deceasedIds) {
            if (id.isEmpty() || id in desired || CuratedGenealogyCatalogue.isPlaceholderId(id)) continue
            val name = referencedNames[id]?.takeIf { it.isNotEmpty() }
                ?: existing[id]?.name
                ?: id
            desired[id] = DesiredEntry(name, LookupPartnerStatus.DECEASED, preBirthDeath = false)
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
            desired[id] = DesiredEntry(name, status, preBirthDeath = false)
        }

        // If a hero left the live roster on a non-empty tick without appearing in deceased/referenced,
        // transition them to NOT_IN_PLAY while preserving their known display name.
        if (liveIds.isNotEmpty()) {
            for ((id, prev) in existing) {
                if (id !in desired && prev.status == LookupPartnerStatus.ACTIVE) {
                    desired[id] = DesiredEntry(prev.name, LookupPartnerStatus.NOT_IN_PLAY, preBirthDeath = false)
                }
            }
        }

        val toInsert = mutableListOf<HeroDirectoryEntity>()
        for ((id, entry) in desired) {
            val prev = existing[id]
            if (prev == null ||
                prev.name != entry.name ||
                prev.status != entry.status ||
                prev.preBirthDeath != entry.preBirthDeath
            ) {
                toInsert += HeroDirectoryEntity(
                    campaignKey = campaignKey,
                    heroId = id,
                    name = entry.name,
                    status = entry.status,
                    observedDay = day,
                    preBirthDeath = entry.preBirthDeath,
                )
            }
        }

        if (toInsert.isNotEmpty()) {
            dao.insertAll(toInsert)
        }

        // Legacy ticks can report an active hero as dead. Use the same precedence
        // for downstream bond/score reconciliation as for the directory above.
        val effectiveDeceased = event.deceasedHeroIds?.let { raw ->
            fun excluded(id: HeroId): Boolean {
                val entry = desired[id.value.trim()] ?: return false
                return entry.status == LookupPartnerStatus.ACTIVE || entry.preBirthDeath
            }
            if (raw.none(::excluded)) raw else raw.filterNotTo(linkedSetOf(), ::excluded)
        }

        return HeroDirectoryRecordResult(
            insertedRows = toInsert.size,
            effectiveDeceasedHeroIds = effectiveDeceased,
            newlySuppressedCount = newlySuppressed,
            retainedSuppressedCount = retainedSuppressed,
            confirmedActiveFromSuppressedCount = confirmedActiveFromSuppressed,
            healedStaleDeceasedCount = healedStaleDeceased,
            preBirthCoverageAvailable = event.preBirthDeathHeroIds != null,
        )
    }
}
