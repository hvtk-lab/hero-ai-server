package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.server.domain.social.model.EvidenceCoverageStatus

/**
 * Shared pure-Kotlin evidence diff and coverage transition engine reused by Family, Organization,
 * and Bond recorders (`#81`, D19/D20). Keeps domain-specific DAOs, entities, and slot keys separate.
 *
 * Guarantees:
 * - Never-observed slots (`priorStatus == null`) stay silent when `observed == null` (`UNAVAILABLE`).
 * - Availability transitions write a coverage row only when status changes.
 * - `observed == null` (`UNAVAILABLE`) never inserts or ends edges.
 * - Only a complete read (`observed != null`) inserts missing edges and ends omitted edges for that slot.
 */
internal class EvidenceDiffAccumulator<K, E, EdgeRow, CoverageRow>(
    activeEdges: List<EdgeRow>,
    latestCoverage: List<CoverageRow>,
    private val edgeSlotKey: (EdgeRow) -> K,
    private val edgeKey: (EdgeRow) -> E,
    private val edgeId: (EdgeRow) -> Long,
    private val coverageSlotKey: (CoverageRow) -> K,
    private val coverageStatus: (CoverageRow) -> EvidenceCoverageStatus,
    private val edgeOrder: Comparator<E>,
    private val buildEdge: (key: K, edge: E) -> EdgeRow,
    private val buildCoverage: (key: K, status: EvidenceCoverageStatus) -> CoverageRow,
) {
    private val activeBySlot: MutableMap<K, MutableList<EdgeRow>> = activeEdges
        .groupBy(edgeSlotKey)
        .mapValues { (_, list) -> list.toMutableList() }
        .toMutableMap()

    private val latestCoverageBySlot: MutableMap<K, EvidenceCoverageStatus> = latestCoverage
        .associate { coverageSlotKey(it) to coverageStatus(it) }
        .toMutableMap()

    val edgesToInsert = mutableListOf<EdgeRow>()
    val edgeIdsToEnd = mutableListOf<Long>()
    val coverageToInsert = mutableListOf<CoverageRow>()

    /** All slot keys currently known from active edges or prior coverage history. */
    fun knownSlotKeys(): Set<K> = activeBySlot.keys + latestCoverageBySlot.keys

    fun applySlot(key: K, observed: Set<E>?) {
        val newStatus = when {
            observed == null -> EvidenceCoverageStatus.UNAVAILABLE
            observed.isEmpty() -> EvidenceCoverageStatus.EMPTY
            else -> EvidenceCoverageStatus.PRESENT
        }
        val priorStatus = latestCoverageBySlot[key]
        if (priorStatus == null && newStatus == EvidenceCoverageStatus.UNAVAILABLE) return

        if (priorStatus != newStatus) {
            coverageToInsert += buildCoverage(key, newStatus)
            latestCoverageBySlot[key] = newStatus
        }

        if (observed == null) return

        val currentRows = activeBySlot.getOrPut(key) { mutableListOf() }
        val currentByEdge = currentRows.associateBy(edgeKey)

        for ((existingKey, existing) in currentByEdge) {
            if (existingKey !in observed) {
                val id = edgeId(existing)
                if (id > 0) edgeIdsToEnd += id
                currentRows.remove(existing)
            }
        }

        for (candidate in observed.sortedWith(edgeOrder)) {
            if (candidate !in currentByEdge) {
                val row = buildEdge(key, candidate)
                edgesToInsert += row
                currentRows += row
            }
        }
    }
}

/**
 * Shared pure-Kotlin rewind & latest-coverage helpers (`#81`, D20).
 * Tie-breaks same-day coverage rows deterministically by `(observedDay, id)`.
 */
internal object EvidenceTimeline {
    fun <T> latestCoverageByKey(
        rows: List<T>,
        cutoffDay: Int,
        isReverted: (T) -> Boolean,
        observedDay: (T) -> Int,
        id: (T) -> Long,
        key: (T) -> Any,
    ): Map<Any, T> {
        val best = linkedMapOf<Any, T>()
        for (row in rows) {
            if (isReverted(row) || observedDay(row) > cutoffDay) continue
            val k = key(row)
            val prev = best[k]
            if (prev == null ||
                observedDay(row) > observedDay(prev) ||
                (observedDay(row) == observedDay(prev) && id(row) > id(prev))
            ) {
                best[k] = row
            }
        }
        return best
    }

    fun isEdgeActiveAt(
        isReverted: Boolean,
        observedDay: Int,
        endedDay: Int?,
        cutoffDay: Int,
    ): Boolean = !isReverted && observedDay <= cutoffDay && (endedDay == null || endedDay > cutoffDay)
}
