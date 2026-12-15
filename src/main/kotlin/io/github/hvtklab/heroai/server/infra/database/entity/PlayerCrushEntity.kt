package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity

@Entity(
    tableName = "player_crushes",
    primaryKeys = ["campaign_key", "hero_id"],
)
data class PlayerCrushEntity(
    @ColumnInfo(name = "campaign_key")
    val campaignKey: String,
    @ColumnInfo(name = "hero_id")
    val heroId: String,
    @ColumnInfo(name = "created_at_epoch_ms")
    val createdAtEpochMs: Long = 0L,
)
