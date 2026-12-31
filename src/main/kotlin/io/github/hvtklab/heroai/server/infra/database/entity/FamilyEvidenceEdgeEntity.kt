package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSource

/**
 * Strictly directional family evidence (`owner_id -> target_id`) from one source and slot.
 * Never mirrored on write; indexed on both `owner_id` and `target_id` for read-side graph traversal.
 * `ended_day` is set only when a subsequent complete read of the same (owner, source, slot) omits the edge.
 */
@Entity(
    tableName = "family_evidence_edges",
    indices = [
        Index(value = ["campaign_key", "is_reverted", "owner_id", "source", "slot", "ended_day"]),
        Index(value = ["campaign_key", "is_reverted", "target_id", "ended_day"]),
        Index(value = ["campaign_key", "is_reverted", "observed_day"]),
        Index(value = ["campaign_key", "is_reverted", "ended_day"]),
    ],
)
data class FamilyEvidenceEdgeEntity(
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
    val source: FamilyEvidenceSource,
    @ColumnInfo(name = "slot")
    val slot: FamilyEvidenceSlot,
    @ColumnInfo(name = "role")
    val role: FamilyEdgeRole,
    @ColumnInfo(name = "unknown_code")
    val unknownCode: Int? = null,
    @ColumnInfo(name = "observed_day")
    val observedDay: Int,
    @ColumnInfo(name = "ended_day")
    val endedDay: Int? = null,
    @ColumnInfo(name = "is_reverted", defaultValue = "0")
    val isReverted: Boolean = false,
)
