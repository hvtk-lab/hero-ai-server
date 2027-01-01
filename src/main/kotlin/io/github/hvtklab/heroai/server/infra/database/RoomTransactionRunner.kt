package io.github.hvtklab.heroai.server.infra.database

import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import io.github.hvtklab.heroai.server.service.TransactionRunner

class RoomTransactionRunner(
    private val database: HeroAiDatabase,
) : TransactionRunner {
    override suspend fun <T> inTransaction(afterCommit: (T) -> Unit, block: suspend () -> T): T {
        return database.useWriterConnection { transactor ->
            transactor.immediateTransaction {
                block()
            }.also(afterCommit)
        }
    }
}
