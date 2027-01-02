package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus

/**
 * Append-on-change directory of real world-truth officers (`ACTIVE`, `DECEASED`, `NOT_IN_PLAY`)
 * per campaign and observed game day. Anonymous curated `placeholder:*` nodes are never stored here.
 */
@Entity(
    tableName = "hero_directory",
    indices = [
        Index(value = ["campaign_key", "hero_id", "observed_day", "is_reverted"]),
        Index(value = ["campaign_key", "is_reverted", "observed_day"]),
    ],
)
data class HeroDirectoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "campaign_key") val campaignKey: String,
    @ColumnInfo(name = "hero_id") val heroId: String,
    val name: String,
    val status: LookupPartnerStatus,
    @ColumnInfo(name = "observed_day") val observedDay: Int,
    @ColumnInfo(name = "is_reverted") val isReverted: Boolean = false,
    @ColumnInfo(name = "pre_birth_death", defaultValue = "0") val preBirthDeath: Boolean = false,
)
