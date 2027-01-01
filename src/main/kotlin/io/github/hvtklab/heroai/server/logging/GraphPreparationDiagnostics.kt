package io.github.hvtklab.heroai.server.logging

import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext

internal class GraphPreparationCounts {
    private data class Snapshot(val campaign: String, val epoch: Long?, val cutoff: Int, val evidence: List<Any?>)
    private val counts = linkedMapOf<Snapshot, Int>()
    val total: Int get() = counts.values.sum()
    val perSnapshot: List<Int> get() = counts.values.toList()

    fun record(campaign: String, epoch: Long?, cutoff: Int, evidence: List<Any?>) {
        counts.merge(Snapshot(campaign, epoch, cutoff, evidence), 1, Int::plus)
    }
}

/** The coroutine-local counter is opt-in and shares the lifetime of a Room transaction. */
internal object GraphPreparationDiagnostics {
    private val current = ThreadLocal<GraphPreparationCounts?>()

    fun record(campaign: String, epoch: Long?, cutoff: Int, evidence: () -> List<Any?>) {
        current.get()?.record(campaign, epoch, cutoff, evidence())
    }

    suspend fun <T> measure(counts: GraphPreparationCounts, block: suspend () -> T): T =
        withContext(current.asContextElement(counts)) { block() }
}
