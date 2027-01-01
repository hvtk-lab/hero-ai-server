package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.EvidenceCoverageStatus

/**
 * Availability transitions (`PRESENT`, `EMPTY`, `UNAVAILABLE`) for one `(owner, source, slot)` bond source (`#81`).
 * Latest row is resolved by `(observed_day DESC, id DESC)`.
 */
@Entity(
    tableName = "bond_evidence_coverage",
    indices = [
        Index(value = ["campaign_key", "owner_id", "source", "slot", "is_reverted", "observed_day", "id"]),
        Index(value = ["campaign_key", "is_reverted", "observed_day"]),
    ],
)
data class BondEvidenceCoverageEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,
    @ColumnInfo(name = "campaign_key")
    val campaignKey: String,
    @ColumnInfo(name = "owner_id")
    val ownerId: String,
    @ColumnInfo(name = "source")
    val source: BondEvidenceSource = BondEvidenceSource.LIVE,
    @ColumnInfo(name = "slot")
    val slot: BondEvidenceSlot,
    @ColumnInfo(name = "status")
    val status: EvidenceCoverageStatus,
    @ColumnInfo(name = "observed_day")
    val observedDay: Int,
    @ColumnInfo(name = "is_reverted", defaultValue = "0")
    val isReverted: Boolean = false,
)
