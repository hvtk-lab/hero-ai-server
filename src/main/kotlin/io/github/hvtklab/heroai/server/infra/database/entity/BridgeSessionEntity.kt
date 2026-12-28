package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.PrimaryKey

@Entity(tableName = "bridge_session")
data class BridgeSessionEntity(
    @PrimaryKey val id: Int = 1,
    val epoch: Long,
    @ColumnInfo(name = "campaign_key") val campaignKey: String,
    @ColumnInfo(name = "rewound_from_day") val rewoundFromDay: Int?,
    @ColumnInfo(name = "batch_sequence") val batchSequence: Long = 0,
    @ColumnInfo(name = "processed_events") val processedEvents: Int = 0,
    @ColumnInfo(name = "queued_commands") val queuedCommands: Int = 0,
    @ColumnInfo(name = "server_version") val serverVersion: String,
    @ColumnInfo(name = "latest_roster_json") val latestRosterJson: String? = null,
    @ColumnInfo(name = "latest_clans_json") val latestClansJson: String? = null,
)
