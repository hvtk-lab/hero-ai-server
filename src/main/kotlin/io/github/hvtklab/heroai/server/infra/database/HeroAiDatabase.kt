package io.github.hvtklab.heroai.server.infra.database

import androidx.room3.AutoMigration
import androidx.room3.ColumnTypeConverters
import androidx.room3.Database
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.hvtklab.heroai.server.infra.database.dao.BondEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.CampaignDao
import io.github.hvtklab.heroai.server.infra.database.dao.FamilyEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.HeroDirectoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.HeroIdentityDao
import io.github.hvtklab.heroai.server.infra.database.dao.BridgeSessionDao
import io.github.hvtklab.heroai.server.infra.database.dao.MemoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.NativeOutgoingBaselineDao
import io.github.hvtklab.heroai.server.infra.database.dao.OrganizationEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.PendingChoiceDao
import io.github.hvtklab.heroai.server.infra.database.dao.PendingCommandDao
import io.github.hvtklab.heroai.server.infra.database.dao.PlayerCrushDao
import io.github.hvtklab.heroai.server.infra.database.dao.RelationshipDao
import io.github.hvtklab.heroai.server.infra.database.dao.SocialBondDao
import io.github.hvtklab.heroai.server.infra.database.entity.BondEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.BondEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.CampaignEntity
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.HeroDirectoryEntity
import io.github.hvtklab.heroai.server.infra.database.entity.HeroIdentityAliasEntity
import io.github.hvtklab.heroai.server.infra.database.entity.HeroIdentityCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.BridgeSessionEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryFtsEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryParticipantEntity
import io.github.hvtklab.heroai.server.infra.database.entity.NativeOutgoingBaselineEntity
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PendingChoiceEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PendingCommandEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PlayerCrushEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import java.io.File
import kotlinx.coroutines.Dispatchers

@Database(
    entities = [
        CampaignEntity::class,
        FamilyEvidenceEdgeEntity::class,
        FamilyEvidenceCoverageEntity::class,
        MemoryEntity::class,
        MemoryParticipantEntity::class,
        MemoryFtsEntity::class,
        RelationshipEntity::class,
        PendingCommandEntity::class,
        PendingChoiceEntity::class,
        BridgeSessionEntity::class,
        PlayerCrushEntity::class,
        BondEvidenceEdgeEntity::class,
        BondEvidenceCoverageEntity::class,
        SocialBondEntity::class,
        NativeOutgoingBaselineEntity::class,
        OrganizationEvidenceEdgeEntity::class,
        OrganizationEvidenceCoverageEntity::class,
        HeroDirectoryEntity::class,
        HeroIdentityAliasEntity::class,
        HeroIdentityCoverageEntity::class,
    ],
    version = 15,
    exportSchema = true,
    autoMigrations = [
        AutoMigration(from = 4, to = 5),
        AutoMigration(from = 5, to = 6),
        AutoMigration(from = 6, to = 7),
        AutoMigration(from = 8, to = 9),
        AutoMigration(from = 9, to = 10),
        AutoMigration(from = 10, to = 11),
        AutoMigration(from = 11, to = 12),
        AutoMigration(from = 13, to = 14),
        AutoMigration(from = 14, to = 15),
    ],
)
@ColumnTypeConverters(RelationTypeConverters::class)
abstract class HeroAiDatabase : RoomDatabase() {
    abstract fun campaignDao(): CampaignDao
    abstract fun familyEvidenceDao(): FamilyEvidenceDao
    abstract fun organizationEvidenceDao(): OrganizationEvidenceDao
    abstract fun heroDirectoryDao(): HeroDirectoryDao
    abstract fun heroIdentityDao(): HeroIdentityDao
    abstract fun memoryDao(): MemoryDao
    abstract fun relationshipDao(): RelationshipDao
    abstract fun pendingCommandDao(): PendingCommandDao
    abstract fun pendingChoiceDao(): PendingChoiceDao
    abstract fun bridgeSessionDao(): BridgeSessionDao
    abstract fun playerCrushDao(): PlayerCrushDao
    abstract fun bondEvidenceDao(): BondEvidenceDao
    abstract fun socialBondDao(): SocialBondDao
    abstract fun nativeOutgoingBaselineDao(): NativeOutgoingBaselineDao
}

private val migration1To2 = object : Migration(1, 2) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE pending_commands ADD COLUMN applied_game_day INTEGER")
        connection.execSQL("ALTER TABLE pending_choices ADD COLUMN resolved_game_day INTEGER")
        connection.execSQL(
            """CREATE TABLE bridge_session (
                id INTEGER NOT NULL PRIMARY KEY, epoch INTEGER NOT NULL, campaign_key TEXT NOT NULL,
                rewound_from_day INTEGER, batch_sequence INTEGER NOT NULL, processed_events INTEGER NOT NULL,
                queued_commands INTEGER NOT NULL, server_version TEXT NOT NULL, latest_roster_json TEXT
            )""",
        )
    }
}

private val migration2To3 = object : Migration(2, 3) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE memories ADD COLUMN localized_description_json TEXT")
    }
}

private val migration3To4 = object : Migration(3, 4) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE memories ADD COLUMN recorded_game_day INTEGER")
    }
}

/**
 * Migrates `relationships` from legacy single-direction `relation_type` (v7) to directed 3-axis
 * columns (`special_role`, `stage_a_to_b`, `stage_b_to_a`, and `b_to_a` metrics). Also resets
 * `campaigns.historical_seeded` so the next tick idempotently backfills exact directional native
 * `outgoingLevels` on untouched rows (including legacy 0-point `HOSTILE` rows).
 */
private val migration7To8 = object : Migration(7, 8) {
    override suspend fun migrate(connection: SQLiteConnection) {
        var hasLegacyRelationType = false
        connection.prepare("PRAGMA table_info(relationships)").use { stmt ->
            while (stmt.step()) {
                if (stmt.getText(1) == "relation_type") {
                    hasLegacyRelationType = true
                    break
                }
            }
        }
        if (!hasLegacyRelationType) return

        connection.execSQL(
            """CREATE TABLE relationships_v8 (
                campaign_key TEXT NOT NULL,
                hero_a_id TEXT NOT NULL,
                hero_b_id TEXT NOT NULL,
                game_day INTEGER NOT NULL,
                favor INTEGER NOT NULL,
                respect INTEGER NOT NULL,
                gratitude INTEGER NOT NULL,
                approval INTEGER NOT NULL,
                favor_b_to_a INTEGER NOT NULL DEFAULT 0,
                respect_b_to_a INTEGER NOT NULL DEFAULT 0,
                gratitude_b_to_a INTEGER NOT NULL DEFAULT 0,
                approval_b_to_a INTEGER NOT NULL DEFAULT 0,
                battle_compat INTEGER NOT NULL,
                social_compat INTEGER NOT NULL,
                special_role TEXT,
                stage_a_to_b TEXT NOT NULL DEFAULT 'NONE',
                stage_b_to_a TEXT NOT NULL DEFAULT 'NONE',
                last_interaction_day INTEGER NOT NULL,
                cooldown_until_month_index INTEGER NOT NULL,
                is_reverted INTEGER NOT NULL,
                PRIMARY KEY(campaign_key, hero_a_id, hero_b_id, game_day)
            )""",
        )
        connection.execSQL(
            """INSERT INTO relationships_v8 (
                campaign_key, hero_a_id, hero_b_id, game_day,
                favor, respect, gratitude, approval,
                favor_b_to_a, respect_b_to_a, gratitude_b_to_a, approval_b_to_a,
                battle_compat, social_compat,
                special_role, stage_a_to_b, stage_b_to_a,
                last_interaction_day, cooldown_until_month_index, is_reverted
            )
            SELECT
                campaign_key, hero_a_id, hero_b_id, game_day,
                favor, respect, gratitude, approval,
                favor, respect, gratitude, approval,
                battle_compat, social_compat,
                CASE relation_type
                    WHEN 'SPOUSE' THEN 'SPOUSE'
                    WHEN 'SWORN_BOND' THEN 'SWORN_BOND'
                    WHEN 'SWORN_SIBLING' THEN 'SWORN_BOND'
                    WHEN 'BELOVED' THEN 'BELOVED'
                    WHEN 'LOVER' THEN 'LOVER'
                    WHEN 'FATHER' THEN 'FATHER'
                    WHEN 'PARENT' THEN 'FATHER'
                    WHEN 'MOTHER' THEN 'MOTHER'
                    WHEN 'CHILDREN' THEN 'CHILD'
                    WHEN 'CHILD' THEN 'CHILD'
                    WHEN 'BROTHER' THEN 'BROTHER'
                    WHEN 'SIBLING' THEN 'BROTHER'
                    WHEN 'SISTER' THEN 'SISTER'
                    ELSE NULL
                END,
                CASE relation_type
                    WHEN 'SPOUSE' THEN 'COUPLE'
                    WHEN 'SWORN_BOND' THEN 'BROTHER'
                    WHEN 'SWORN_SIBLING' THEN 'BROTHER'
                    WHEN 'BELOVED' THEN 'GIRLFRIEND'
                    WHEN 'LOVER' THEN 'LOVER'
                    WHEN 'FATHER' THEN 'SAME_BLOOD'
                    WHEN 'PARENT' THEN 'SAME_BLOOD'
                    WHEN 'MOTHER' THEN 'SAME_BLOOD'
                    WHEN 'CHILDREN' THEN 'SAME_BLOOD'
                    WHEN 'CHILD' THEN 'SAME_BLOOD'
                    WHEN 'BROTHER' THEN 'SAME_BLOOD'
                    WHEN 'SIBLING' THEN 'SAME_BLOOD'
                    WHEN 'SISTER' THEN 'SAME_BLOOD'
                    WHEN 'FRIEND' THEN
                        CASE
                            WHEN (favor + respect + gratitude + approval) >= 1000 THEN 'BEST_FRIEND'
                            WHEN (favor + respect + gratitude + approval) >= 600 THEN 'GOOD_FRIEND'
                            ELSE 'FRIEND'
                        END
                    WHEN 'CLOSE_FRIEND' THEN 'GOOD_FRIEND'
                    ELSE 'NONE'
                END,
                CASE relation_type
                    WHEN 'SPOUSE' THEN 'COUPLE'
                    WHEN 'SWORN_BOND' THEN 'BROTHER'
                    WHEN 'SWORN_SIBLING' THEN 'BROTHER'
                    WHEN 'BELOVED' THEN 'GIRLFRIEND'
                    WHEN 'LOVER' THEN 'LOVER'
                    WHEN 'FATHER' THEN 'SAME_BLOOD'
                    WHEN 'PARENT' THEN 'SAME_BLOOD'
                    WHEN 'MOTHER' THEN 'SAME_BLOOD'
                    WHEN 'CHILDREN' THEN 'SAME_BLOOD'
                    WHEN 'CHILD' THEN 'SAME_BLOOD'
                    WHEN 'BROTHER' THEN 'SAME_BLOOD'
                    WHEN 'SIBLING' THEN 'SAME_BLOOD'
                    WHEN 'SISTER' THEN 'SAME_BLOOD'
                    WHEN 'FRIEND' THEN
                        CASE
                            WHEN (favor + respect + gratitude + approval) >= 1000 THEN 'BEST_FRIEND'
                            WHEN (favor + respect + gratitude + approval) >= 600 THEN 'GOOD_FRIEND'
                            ELSE 'FRIEND'
                        END
                    WHEN 'CLOSE_FRIEND' THEN 'GOOD_FRIEND'
                    ELSE 'NONE'
                END,
                last_interaction_day, cooldown_until_month_index, is_reverted
            FROM relationships""",
        )
        connection.execSQL("DROP TABLE relationships")
        connection.execSQL("ALTER TABLE relationships_v8 RENAME TO relationships")
        connection.execSQL(
            "CREATE INDEX index_relationships_campaign_key_is_reverted_game_day " +
                "ON relationships (campaign_key, is_reverted, game_day)",
        )
        connection.execSQL(
            "CREATE INDEX index_relationships_campaign_key_hero_a_id_hero_b_id_is_reverted_game_day " +
                "ON relationships (campaign_key, hero_a_id, hero_b_id, is_reverted, game_day)",
        )
        connection.execSQL("UPDATE campaigns SET historical_seeded = 0")
    }
}

internal const val SOCIAL_BONDS_ACTIVE_INSERT_TRIGGER_SQL =
    "CREATE TRIGGER IF NOT EXISTS trg_social_bonds_no_duplicate_active_insert " +
        "BEFORE INSERT ON social_bonds " +
        "WHEN NEW.is_reverted = 0 AND NEW.status = 'ACTIVE' " +
        "BEGIN " +
        "SELECT RAISE(ABORT, 'Duplicate ACTIVE social_bonds pair') " +
        "WHERE EXISTS (" +
        "SELECT 1 FROM social_bonds " +
        "WHERE campaign_key = NEW.campaign_key " +
        "AND hero_a_id = NEW.hero_a_id " +
        "AND hero_b_id = NEW.hero_b_id " +
        "AND is_reverted = 0 " +
        "AND status = 'ACTIVE'" +
        "); " +
        "END"

internal const val SOCIAL_BONDS_ACTIVE_UPDATE_TRIGGER_SQL =
    "CREATE TRIGGER IF NOT EXISTS trg_social_bonds_no_duplicate_active_update " +
        "BEFORE UPDATE OF campaign_key, hero_a_id, hero_b_id, is_reverted, status ON social_bonds " +
        "WHEN NEW.is_reverted = 0 AND NEW.status = 'ACTIVE' " +
        "BEGIN " +
        "SELECT RAISE(ABORT, 'Duplicate ACTIVE social_bonds pair') " +
        "WHERE EXISTS (" +
        "SELECT 1 FROM social_bonds " +
        "WHERE id != NEW.id " +
        "AND campaign_key = NEW.campaign_key " +
        "AND hero_a_id = NEW.hero_a_id " +
        "AND hero_b_id = NEW.hero_b_id " +
        "AND is_reverted = 0 " +
        "AND status = 'ACTIVE'" +
        "); " +
        "END"

fun openHeroAiDatabase(dbPath: String, driver: androidx.sqlite.SQLiteDriver = BundledSQLiteDriver()): HeroAiDatabase {
    val dbFile = File(dbPath)
    dbFile.parentFile?.mkdirs()

    return Room.databaseBuilder<HeroAiDatabase>(name = dbFile.absolutePath)
        .setDriver(driver)
        .addMigrations(migration1To2, migration2To3, migration3To4, migration7To8, migration12To13)
        .addCallback(
            object : RoomDatabase.Callback() {
                override suspend fun onCreate(connection: SQLiteConnection) {
                    connection.execSQL(SOCIAL_BONDS_ACTIVE_INSERT_TRIGGER_SQL)
                    connection.execSQL(SOCIAL_BONDS_ACTIVE_UPDATE_TRIGGER_SQL)
                }

                override suspend fun onOpen(connection: SQLiteConnection) {
                    connection.execSQL("DROP INDEX IF EXISTS index_social_bonds_unique_active_pair")
                    connection.execSQL(SOCIAL_BONDS_ACTIVE_INSERT_TRIGGER_SQL)
                    connection.execSQL(SOCIAL_BONDS_ACTIVE_UPDATE_TRIGGER_SQL)
                }
            },
        )
        .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
}
