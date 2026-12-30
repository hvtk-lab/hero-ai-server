package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import io.github.hvtklab.heroai.server.domain.social.model.FamilyCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSource

/**
 * Records availability transitions (`PRESENT`, `EMPTY`, `UNAVAILABLE`) for one (owner, source, slot).
 * Keeps failed reads (`UNAVAILABLE`) distinct from confirmed empty reads (`EMPTY`) without erasing prior edges.
 */
@Entity(
    tableName = "family_evidence_coverage",
    indices = [
        Index(value = ["campaign_key", "is_reverted", "owner_id", "source", "slot", "observed_day"]),
        Index(value = ["campaign_key", "is_reverted", "observed_day"]),
    ],
)
data class FamilyEvidenceCoverageEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,
    @ColumnInfo(name = "campaign_key")
    val campaignKey: String,
    @ColumnInfo(name = "owner_id")
    val ownerId: String,
    @ColumnInfo(name = "source")
    val source: FamilyEvidenceSource,
    @ColumnInfo(name = "slot")
    val slot: FamilyEvidenceSlot,
    @ColumnInfo(name = "status")
    val status: FamilyCoverageStatus,
    @ColumnInfo(name = "observed_day")
    val observedDay: Int,
    @ColumnInfo(name = "is_reverted", defaultValue = "0")
    val isReverted: Boolean = false,
)
