package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity

@Entity(
    tableName = "native_outgoing_baselines",
    primaryKeys = ["campaign_key", "owner_id", "partner_id"],
)
data class NativeOutgoingBaselineEntity(
    @ColumnInfo(name = "campaign_key") val campaignKey: String,
    @ColumnInfo(name = "owner_id") val ownerId: String,
    @ColumnInfo(name = "partner_id") val partnerId: String,
    @ColumnInfo(name = "last_observed_tier") val lastObservedTier: Int,
    @ColumnInfo(name = "updated_day") val updatedDay: Int,
    @ColumnInfo(name = "is_reverted", defaultValue = "0") val isReverted: Boolean = false,
)
