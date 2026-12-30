package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey

/** A change in one owner's coverage or claims. A later gap never overwrites the earlier report. */
@Entity(
    tableName = "family_evidence",
    indices = [Index(value = ["campaign_key", "is_reverted", "owner_id", "observed_day"])],
)
data class FamilyEvidenceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "campaign_key") val campaignKey: String,
    @ColumnInfo(name = "owner_id") val ownerId: String,
    @ColumnInfo(name = "observed_day") val observedDay: Int,
    @ColumnInfo(name = "scenario_json") val scenarioJson: String?,
    @ColumnInfo(name = "live_json") val liveJson: String?,
    @ColumnInfo(name = "is_reverted", defaultValue = "0") val isReverted: Boolean = false,
)
