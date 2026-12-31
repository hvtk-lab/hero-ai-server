package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationScope

/**
 * Normalized organization/service evidence (`(scope, organization_id) -> hero_id`) from one source and slot.
 * `ended_day` is set only when a subsequent complete read of the same (scope, organization_id, source, slot) omits the edge.
 */
@Entity(
    tableName = "organization_evidence_edges",
    indices = [
        Index(value = ["campaign_key", "is_reverted", "organization_scope", "organization_id", "source", "slot", "ended_day"]),
        Index(value = ["campaign_key", "is_reverted", "hero_id", "ended_day"]),
        Index(value = ["campaign_key", "is_reverted", "observed_day"]),
        Index(value = ["campaign_key", "is_reverted", "ended_day"]),
    ],
)
data class OrganizationEvidenceEdgeEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,
    @ColumnInfo(name = "campaign_key")
    val campaignKey: String,
    @ColumnInfo(name = "organization_scope")
    val organizationScope: OrganizationScope,
    @ColumnInfo(name = "organization_id")
    val organizationId: String,
    @ColumnInfo(name = "hero_id")
    val heroId: String,
    @ColumnInfo(name = "source")
    val source: OrganizationEvidenceSource,
    @ColumnInfo(name = "slot")
    val slot: OrganizationEvidenceSlot,
    @ColumnInfo(name = "role")
    val role: OrganizationEdgeRole,
    @ColumnInfo(name = "observed_day")
    val observedDay: Int,
    @ColumnInfo(name = "ended_day")
    val endedDay: Int? = null,
    @ColumnInfo(name = "is_reverted", defaultValue = "0")
    val isReverted: Boolean = false,
)
