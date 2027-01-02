package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.server.domain.social.model.EvidenceCoverageStatus
import io.github.hvtklab.heroai.server.infra.database.dao.HeroIdentityDao
import io.github.hvtklab.heroai.server.infra.database.entity.HeroIdentityAliasEntity
import io.github.hvtklab.heroai.server.infra.database.entity.HeroIdentityCoverageEntity

/**
 * Records campaign-scoped native hero identity replacements and coverage transitions (M2 F1, D3).
 *
 * - `tick.heroIdentities == null`: unavailable read; preserves all active aliases and records
 *   `UNAVAILABLE` coverage if status changed.
 * - `tick.heroIdentities` with empty map: confirmed empty read; ends prior active aliases at `day`
 *   and records `EMPTY` coverage.
 * - `tick.heroIdentities` with entries: diffs against currently active aliases in stable order
 *   so repeated ticks produce zero duplicate rows while same-day or later changes close old rows
 *   and open new rows cleanly.
 */
internal suspend fun HeroIdentityDao.recordHeroIdentities(campaignKey: String, tick: DayTickEvent) {
    val day = tick.date.gameDay
    val snapshot = tick.heroIdentities
    val latestCoverage = findLatestCoverageAt(campaignKey, day)

    if (snapshot == null) {
        if (latestCoverage?.status != EvidenceCoverageStatus.UNAVAILABLE) {
            insertCoverage(
                HeroIdentityCoverageEntity(
                    campaignKey = campaignKey,
                    observedDay = day,
                    status = EvidenceCoverageStatus.UNAVAILABLE,
                ),
            )
        }
        return
    }

    val desired = snapshot.replacements.entries
        .map { it.key.value to it.value.value }
        .sortedWith(compareBy({ it.first }, { it.second }))
    val desiredSet = desired.toHashSet()

    val active = findActiveAliases(campaignKey)
    val activeByPair = linkedMapOf<Pair<String, String>, MutableList<HeroIdentityAliasEntity>>()
    for (row in active) {
        activeByPair.getOrPut(row.historicalId to row.runtimeId) { mutableListOf() }.add(row)
    }

    val idsToEnd = mutableListOf<Long>()
    for ((pair, rows) in activeByPair) {
        if (pair !in desiredSet) {
            rows.forEach { idsToEnd += it.id }
        } else if (rows.size > 1) {
            // Keep oldest active row; end any stray duplicate.
            rows.drop(1).forEach { idsToEnd += it.id }
        }
    }
    if (idsToEnd.isNotEmpty()) {
        idsToEnd.chunked(500).forEach { chunk -> markAliasesEnded(chunk, day) }
    }

    val toInsert = desired
        .filterNot { it in activeByPair }
        .map { (historicalId, runtimeId) ->
            HeroIdentityAliasEntity(
                campaignKey = campaignKey,
                historicalId = historicalId,
                runtimeId = runtimeId,
                observedDay = day,
            )
        }
    if (toInsert.isNotEmpty()) {
        insertAliases(toInsert)
    }

    val nextStatus = if (desired.isEmpty()) EvidenceCoverageStatus.EMPTY else EvidenceCoverageStatus.PRESENT
    if (latestCoverage?.status != nextStatus) {
        insertCoverage(
            HeroIdentityCoverageEntity(
                campaignKey = campaignKey,
                observedDay = day,
                status = nextStatus,
            ),
        )
    }
}
