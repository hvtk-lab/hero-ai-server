package io.github.hvtklab.heroai.server.logging

import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Compact single-line structured `key=value` SLF4J helpers for `stderr` -> `BepInEx/LogOutput.log`.
 * Strictly separate from player-facing Social Journal (`MemoryEntity`) rows.
 */
internal object DiagLog {
    val social: Logger = LoggerFactory.getLogger("HVTK-Social")
    val bridge: Logger = LoggerFactory.getLogger("HVTK-Bridge")
    val session: Logger = LoggerFactory.getLogger("HVTK-Session")
    val sql: Logger = LoggerFactory.getLogger("HVTK-SQL")

    fun line(event: String, vararg fields: Pair<String, Any?>): String = buildString {
        append(event)
        for ((key, value) in fields) {
            append(' ')
            append(key)
            append('=')
            appendFormattedValue(value)
        }
    }

    private fun StringBuilder.appendFormattedValue(value: Any?) {
        if (value == null) {
            append("null")
            return
        }
        val raw = value.toString().replace('\r', ' ').replace('\n', ' ').replace('\t', ' ')
        if (raw.isEmpty() || raw.any { it == ' ' || it == '"' || it == '=' }) {
            append('"')
            for (ch in raw) {
                if (ch == '"') append("\\\"") else append(ch)
            }
            append('"')
        } else {
            append(raw)
        }
    }
}
