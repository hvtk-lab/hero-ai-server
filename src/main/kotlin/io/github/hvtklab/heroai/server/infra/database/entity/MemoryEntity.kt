package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemorySource

@Entity(
    tableName = "memories",
    indices = [
        Index(value = ["campaign_key", "is_reverted", "game_day"]),
    ],
)
data class MemoryEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    @ColumnInfo(name = "campaign_key")
    val campaignKey: String,
    @ColumnInfo(name = "game_day")
    val gameDay: Int,
    val source: MemorySource,
    val category: MemoryCategory,
    @ColumnInfo(name = "city_id")
    val cityId: String? = null,
    val content: String,
    @ColumnInfo(name = "is_reverted")
    val isReverted: Boolean = false,
    @ColumnInfo(name = "localized_description_json")
    val localizedDescriptionJson: String? = null,
    // Backdated journal entries depend on a later snapshot. Other rows use gameDay.
    @ColumnInfo(name = "recorded_game_day")
    val recordedGameDay: Int? = null,
    @ColumnInfo(name = "primary_reason_code")
    val primaryReasonCode: String? = null,
    @ColumnInfo(name = "reason_details_json")
    val reasonDetailsJson: String? = null,
)
