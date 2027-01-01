package io.github.hvtklab.heroai.server.service

interface TransactionRunner {
    suspend fun <T> inTransaction(block: suspend () -> T): T =
        inTransaction(afterCommit = {}, block = block)

    /** Runs [afterCommit] with the writer still acquired. Callbacks must not access the database. */
    suspend fun <T> inTransaction(afterCommit: (T) -> Unit, block: suspend () -> T): T
}
