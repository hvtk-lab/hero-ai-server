package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus

/**
 * Canonical-pair (`HeroPair.of`) mutable social bond episode (`#81`, D15/D16/D18).
 * Invariant: at most one non-reverted `ACTIVE` episode per `(campaign_key, hero_a_id, hero_b_id)`.
 */
@Entity(
    tableName = "social_bonds",
    indices = [
        Index(value = ["campaign_key", "hero_a_id", "hero_b_id", "is_reverted", "status"]),
        Index(value = ["campaign_key", "hero_a_id", "is_reverted", "status"]),
        Index(value = ["campaign_key", "hero_b_id", "is_reverted", "status"]),
        Index(value = ["campaign_key", "is_reverted", "started_day"]),
        Index(value = ["campaign_key", "is_reverted", "ended_day"]),
    ],
)
data class SocialBondEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,
    @ColumnInfo(name = "campaign_key")
    val campaignKey: String,
    @ColumnInfo(name = "hero_a_id")
    val heroAId: String,
    @ColumnInfo(name = "hero_b_id")
    val heroBId: String,
    @ColumnInfo(name = "bond_type")
    val bondType: BondType,
    @ColumnInfo(name = "status")
    val status: SocialBondStatus = SocialBondStatus.ACTIVE,
    @ColumnInfo(name = "source")
    val source: SocialBondSource = SocialBondSource.NATIVE,
    @ColumnInfo(name = "started_day")
    val startedDay: Int,
    @ColumnInfo(name = "ended_day")
    val endedDay: Int? = null,
    @ColumnInfo(name = "end_reason")
    val endReason: SocialBondEndReason? = null,
    @ColumnInfo(name = "native_confirmed_game_day")
    val nativeConfirmedGameDay: Int? = null,
    @ColumnInfo(name = "is_reverted", defaultValue = "0")
    val isReverted: Boolean = false,
)
