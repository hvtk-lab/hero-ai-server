package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey

/**
 * Campaign-scoped, cutoff-aware historical-to-runtime hero identity alias (`FDJBDOAONLG.GNHKEFIMIMC`, M2 F1).
 * Never rewrites stored keys in other tables (D5); rewind soft-reverts future rows and reopens ended rows.
 */
@Entity(
    tableName = "hero_identity_aliases",
    indices = [
        Index(value = ["campaign_key", "is_reverted", "ended_day"]),
        Index(value = ["campaign_key", "historical_id", "is_reverted", "ended_day"]),
        Index(value = ["campaign_key", "runtime_id", "is_reverted", "ended_day"]),
        Index(value = ["campaign_key", "observed_day"]),
    ],
)
data class HeroIdentityAliasEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,
    @ColumnInfo(name = "campaign_key")
    val campaignKey: String,
    @ColumnInfo(name = "historical_id")
    val historicalId: String,
    @ColumnInfo(name = "runtime_id")
    val runtimeId: String,
    @ColumnInfo(name = "observed_day")
    val observedDay: Int,
    @ColumnInfo(name = "ended_day")
    val endedDay: Int? = null,
    @ColumnInfo(name = "is_reverted", defaultValue = "0")
    val isReverted: Boolean = false,
)
