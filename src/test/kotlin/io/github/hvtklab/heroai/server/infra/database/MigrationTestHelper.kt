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
    if (targetVersion < 14) {
        connection.execSQL("DROP TABLE IF EXISTS hero_identity_aliases")
        connection.execSQL("DROP TABLE IF EXISTS hero_identity_coverage")
    }
    if (targetVersion < 12) {
        connection.execSQL("DROP TABLE IF EXISTS hero_directory")
    } else if (targetVersion < 15) {
        connection.execSQL("DROP TABLE IF EXISTS hero_directory")
        connection.execSQL(
            """CREATE TABLE hero_directory (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                campaign_key TEXT NOT NULL,
                hero_id TEXT NOT NULL,
                name TEXT NOT NULL,
                status TEXT NOT NULL,
                observed_day INTEGER NOT NULL,
                is_reverted INTEGER NOT NULL
            )""",
        )
        connection.execSQL(
            "CREATE INDEX index_hero_directory_campaign_key_hero_id_observed_day_is_reverted " +
                "ON hero_directory (campaign_key, hero_id, observed_day, is_reverted)",
        )
        connection.execSQL(
            "CREATE INDEX index_hero_directory_campaign_key_is_reverted_observed_day " +
                "ON hero_directory (campaign_key, is_reverted, observed_day)",
        )
    }
}
