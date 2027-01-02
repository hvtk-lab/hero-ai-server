package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import io.github.hvtklab.heroai.server.domain.social.model.EvidenceCoverageStatus

/**
 * Campaign-scoped coverage log for native hero identity reads (`PRESENT`, `EMPTY`, `UNAVAILABLE`, M2 F1).
 * Distinguishes confirmed empty snapshots from unavailable/unobserved reads.
 */
@Entity(
    tableName = "hero_identity_coverage",
    indices = [
        Index(value = ["campaign_key", "is_reverted", "observed_day"]),
    ],
)
data class HeroIdentityCoverageEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,
    @ColumnInfo(name = "campaign_key")
    val campaignKey: String,
    @ColumnInfo(name = "observed_day")
    val observedDay: Int,
    @ColumnInfo(name = "status")
    val status: EvidenceCoverageStatus,
    @ColumnInfo(name = "is_reverted", defaultValue = "0")
    val isReverted: Boolean = false,
)
