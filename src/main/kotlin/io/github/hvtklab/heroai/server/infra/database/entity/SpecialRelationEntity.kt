package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationSource
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationStatus

/**
 * Directed special-relation record (`owner_id -> partner_id`, e.g. `FATHER`, `CHILD`, `SPOUSE`, `SWORN_BOND`).
 *
 * Preserves both directionality (kinship roles) and historical bond lifecycle (`ACTIVE` / `ENDED` with
 * `PARTNER_DIED`, `DIVORCED`, `SUPERSEDED`), cleanly separated from `is_reverted` (session rewind only).
 */
@Entity(
    tableName = "special_relations",
    indices = [
        Index(value = ["campaign_key", "owner_id", "is_reverted", "status"]),
        Index(value = ["campaign_key", "owner_id", "partner_id", "is_reverted"]),
        Index(value = ["campaign_key", "is_reverted", "started_day"]),
        Index(value = ["campaign_key", "is_reverted", "ended_day"]),
    ],
)
data class SpecialRelationEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,
    @ColumnInfo(name = "campaign_key")
    val campaignKey: String,
    @ColumnInfo(name = "owner_id")
    val ownerId: String,
    @ColumnInfo(name = "partner_id")
    val partnerId: String,
    @ColumnInfo(name = "role")
    val role: SpecialRelationType,
    @ColumnInfo(name = "status")
    val status: SpecialRelationStatus = SpecialRelationStatus.ACTIVE,
    @ColumnInfo(name = "end_reason")
    val endReason: SpecialRelationEndReason? = null,
    @ColumnInfo(name = "source")
    val source: SpecialRelationSource = SpecialRelationSource.NATIVE,
    @ColumnInfo(name = "started_day")
    val startedDay: Int,
    @ColumnInfo(name = "ended_day")
    val endedDay: Int? = null,
    @ColumnInfo(name = "is_reverted")
    val isReverted: Boolean = false,
)
