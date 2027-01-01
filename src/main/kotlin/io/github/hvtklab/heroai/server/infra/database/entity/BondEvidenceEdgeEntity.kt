package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceType

/**
 * Strictly directional mutable-bond evidence (`owner_id -> target_id`) from a live native slot (`#81`).
 * Never stores simulation or legacy observations as `LIVE`.
 * `ended_day` is set only when a subsequent complete read of the same `(owner, source, slot)` omits the edge.
 */
@Entity(
    tableName = "bond_evidence_edges",
    indices = [
        Index(value = ["campaign_key", "owner_id", "source", "slot", "is_reverted", "ended_day"]),
        Index(value = ["campaign_key", "target_id", "is_reverted", "ended_day"]),
        Index(value = ["campaign_key", "observed_day"]),
        Index(value = ["campaign_key", "is_reverted", "ended_day"]),
    ],
)
data class BondEvidenceEdgeEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,
    @ColumnInfo(name = "campaign_key")
    val campaignKey: String,
    @ColumnInfo(name = "owner_id")
    val ownerId: String,
    @ColumnInfo(name = "target_id")
    val targetId: String,
    @ColumnInfo(name = "source")
    val source: BondEvidenceSource = BondEvidenceSource.LIVE,
    @ColumnInfo(name = "slot")
    val slot: BondEvidenceSlot,
    @ColumnInfo(name = "bond_type")
    val bondType: BondEvidenceType,
    @ColumnInfo(name = "observed_day")
    val observedDay: Int,
    @ColumnInfo(name = "ended_day")
    val endedDay: Int? = null,
    @ColumnInfo(name = "is_reverted", defaultValue = "0")
    val isReverted: Boolean = false,
)
