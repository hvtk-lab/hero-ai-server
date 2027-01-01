package io.github.hvtklab.heroai.server.infra.database

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext

/** Counts statements only in opted-in transaction scopes. SQL values and text are never logged. */
internal class SqlDiagnostics(private val delegate: SQLiteDriver) : SQLiteDriver by delegate {
    private val measurements = ThreadLocal<SqlStatementCounts?>()

    suspend fun <T> measure(counts: SqlStatementCounts, block: suspend () -> T): T {
        return withContext(measurements.asContextElement(counts)) { block() }
    }

    override fun open(fileName: String): SQLiteConnection {
        val connection = delegate.open(fileName)
        return object : SQLiteConnection by connection {
            override fun prepare(sql: String): SQLiteStatement {
                val statement = connection.prepare(sql)
                return object : SQLiteStatement by statement {
                    private var firstStep = true

                    override fun step(): Boolean {
                        if (firstStep) {
                            measurements.get()?.record(sql)
                            firstStep = false
                        }
                        return statement.step()
                    }

                    override fun reset() {
                        statement.reset()
                        firstStep = true
                    }
                }
            }
        }
    }
}

internal class SqlStatementCounts {
    private val readsByStatement = hashMapOf<String, Int>()
    var statements = 0
        private set
    var reads = 0
        private set
    var repeatedReads = 0
        private set

    fun readsFrom(table: String): Int = readsByStatement.entries.sumOf { (sql, count) ->
        if (sql.contains("FROM $table", ignoreCase = true)) count else 0
    }

    fun record(sql: String) {
        statements++
        val trimmed = sql.trimStart()
        if (!trimmed.startsWith("SELECT", ignoreCase = true) && !trimmed.startsWith("WITH", ignoreCase = true)) return
        reads++
        val count = readsByStatement.merge(sql, 1, Int::plus) ?: return
        if (count > 1) repeatedReads++
    }
}
