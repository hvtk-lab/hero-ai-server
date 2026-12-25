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
import io.github.hvtklab.heroai.server.infra.database.dao.CampaignDao
import io.github.hvtklab.heroai.server.infra.database.dao.BridgeSessionDao
import io.github.hvtklab.heroai.server.infra.database.dao.MemoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.PendingChoiceDao
import io.github.hvtklab.heroai.server.infra.database.dao.PendingCommandDao
import io.github.hvtklab.heroai.server.infra.database.dao.PlayerCrushDao
import io.github.hvtklab.heroai.server.infra.database.dao.RelationshipDao
import io.github.hvtklab.heroai.server.infra.database.dao.SpecialRelationDao
import io.github.hvtklab.heroai.server.infra.database.entity.CampaignEntity
import io.github.hvtklab.heroai.server.infra.database.entity.BridgeSessionEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryFtsEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryParticipantEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PendingChoiceEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PendingCommandEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PlayerCrushEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SpecialRelationEntity
import java.io.File
import kotlinx.coroutines.Dispatchers

@Database(
    entities = [
        CampaignEntity::class,
        MemoryEntity::class,
        MemoryParticipantEntity::class,
        MemoryFtsEntity::class,
        RelationshipEntity::class,
        PendingCommandEntity::class,
        PendingChoiceEntity::class,
        BridgeSessionEntity::class,
        PlayerCrushEntity::class,
        SpecialRelationEntity::class,
    ],
    version = 7,
    exportSchema = true,
    autoMigrations = [
        AutoMigration(from = 4, to = 5),
        AutoMigration(from = 5, to = 6),
        AutoMigration(from = 6, to = 7),
    ],
)
@ColumnTypeConverters(RelationTypeConverters::class)
abstract class HeroAiDatabase : RoomDatabase() {
    abstract fun campaignDao(): CampaignDao
    abstract fun memoryDao(): MemoryDao
    abstract fun relationshipDao(): RelationshipDao
    abstract fun pendingCommandDao(): PendingCommandDao
    abstract fun pendingChoiceDao(): PendingChoiceDao
    abstract fun bridgeSessionDao(): BridgeSessionDao
    abstract fun playerCrushDao(): PlayerCrushDao
    abstract fun specialRelationDao(): SpecialRelationDao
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

fun openHeroAiDatabase(dbPath: String): HeroAiDatabase {
    val dbFile = File(dbPath)
    dbFile.parentFile?.mkdirs()

    return Room.databaseBuilder<HeroAiDatabase>(name = dbFile.absolutePath)
        .setDriver(BundledSQLiteDriver())
        .addMigrations(migration1To2, migration2To3, migration3To4)
        .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
}
