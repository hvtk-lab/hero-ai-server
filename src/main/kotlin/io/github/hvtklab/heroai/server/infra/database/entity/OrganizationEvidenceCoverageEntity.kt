package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationScope

/**
 * Records availability transitions (`PRESENT`, `EMPTY`, `UNAVAILABLE`) for one (scope, organization_id, source, slot).
 * Keeps failed reads (`UNAVAILABLE`) distinct from confirmed empty reads (`EMPTY`) without erasing prior edges.
 */
@Entity(
    tableName = "organization_evidence_coverage",
    indices = [
        Index(value = ["campaign_key", "is_reverted", "organization_scope", "organization_id", "source", "slot", "observed_day"]),
        Index(value = ["campaign_key", "is_reverted", "observed_day"]),
    ],
)
data class OrganizationEvidenceCoverageEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,
    @ColumnInfo(name = "campaign_key")
    val campaignKey: String,
    @ColumnInfo(name = "organization_scope")
    val organizationScope: OrganizationScope,
    @ColumnInfo(name = "organization_id")
    val organizationId: String,
    @ColumnInfo(name = "source")
    val source: OrganizationEvidenceSource,
    @ColumnInfo(name = "slot")
    val slot: OrganizationEvidenceSlot,
    @ColumnInfo(name = "status")
    val status: OrganizationCoverageStatus,
    @ColumnInfo(name = "observed_day")
    val observedDay: Int,
    @ColumnInfo(name = "is_reverted", defaultValue = "0")
    val isReverted: Boolean = false,
)
