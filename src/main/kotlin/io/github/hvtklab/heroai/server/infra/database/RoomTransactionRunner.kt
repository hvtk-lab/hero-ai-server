package io.github.hvtklab.heroai.server.infra.database

import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import io.github.hvtklab.heroai.server.logging.DiagLog
import io.github.hvtklab.heroai.server.service.BridgeSessionConflict
import io.github.hvtklab.heroai.server.service.TransactionRunner
import kotlinx.coroutines.CancellationException

class RoomTransactionRunner internal constructor(
    private val database: HeroAiDatabase,
    private val diagnostics: SqlDiagnostics?,
) : TransactionRunner {
    constructor(database: HeroAiDatabase) : this(database, null)

    override suspend fun <T> inTransaction(afterCommit: (T) -> Unit, block: suspend () -> T): T {
        return database.useWriterConnection { transactor ->
            suspend fun execute(): T {
                val result: T = try {
                    transactor.immediateTransaction<T> { block() }
                } catch (failure: Exception) {
                    if (failure !is BridgeSessionConflict && failure !is CancellationException) {
                        DiagLog.sql.error("database_transaction_failed", failure)
                    }
                    throw failure
                }
                // Publish immediately after commit while the writer is still acquired.
                afterCommit(result)
                return result
            }
            if (diagnostics == null) {
                execute()
            } else {
                val counts = SqlStatementCounts()
                val result = diagnostics.measure(counts, ::execute)
                DiagLog.sql.debug(DiagLog.line(
                    "database_transaction",
                    "statements" to counts.statements, "reads" to counts.reads, "repeatedReads" to counts.repeatedReads,
                ))
                result
            }
        }
    }
}
