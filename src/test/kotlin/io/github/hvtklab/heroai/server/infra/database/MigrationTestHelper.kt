package io.github.hvtklab.heroai.server.infra.database

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Reverts a Room v13 schema back to its pre-v13 shape (dropping `bond_evidence_*` and
 * `social_bonds`, restoring `relationships.special_role` and `special_relations`) so legacy
 * migration tests (`v1..v11 → v13`) exercise the full chain including `migration12To13`.
 */
internal fun downgradeV13TablesToVersion(connection: SQLiteConnection, targetVersion: Int, restoreRelationshipsSpecialRole: Boolean = true) {
    connection.execSQL("DROP TABLE IF EXISTS bond_evidence_edges")
    connection.execSQL("DROP TABLE IF EXISTS bond_evidence_coverage")
    connection.execSQL("DROP TABLE IF EXISTS social_bonds")
    connection.execSQL("DROP TABLE IF EXISTS special_relations")
    if (targetVersion >= 7) {
        connection.execSQL(
            """CREATE TABLE special_relations (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                campaign_key TEXT NOT NULL,
                owner_id TEXT NOT NULL,
                partner_id TEXT NOT NULL,
                role TEXT NOT NULL,
                status TEXT NOT NULL,
                source TEXT NOT NULL,
                started_day INTEGER NOT NULL,
                ended_day INTEGER,
                end_reason TEXT,
                is_reverted INTEGER NOT NULL DEFAULT 0
            )""",
        )
    }
    if (restoreRelationshipsSpecialRole) {
        connection.execSQL("ALTER TABLE relationships ADD COLUMN special_role TEXT")
    }
}
