package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import io.github.hvtklab.heroai.contract.social.model.RelationStage

/**
 * Directed relationship metrics, stages, compatibility, and cooldowns for one canonical pair (`#81`, D21).
 * Mutable social bonds live in `social_bonds`; biological family evidence lives in `family_evidence_*`.
 */
@Entity(
    tableName = "relationships",
    primaryKeys = ["campaign_key", "hero_a_id", "hero_b_id", "game_day"],
    indices = [
        Index(value = ["campaign_key", "is_reverted", "game_day"]),
        Index(value = ["campaign_key", "hero_a_id", "hero_b_id", "is_reverted", "game_day"]),
    ],
)
data class RelationshipEntity(
    @ColumnInfo(name = "campaign_key")
    val campaignKey: String,
    @ColumnInfo(name = "hero_a_id")
    val heroAId: String,
    @ColumnInfo(name = "hero_b_id")
    val heroBId: String,
    @ColumnInfo(name = "game_day")
    val gameDay: Int,
    @ColumnInfo(name = "favor")
    val favor: Int = 0,
    @ColumnInfo(name = "respect")
    val respect: Int = 0,
    @ColumnInfo(name = "gratitude")
    val gratitude: Int = 0,
    @ColumnInfo(name = "approval")
    val approval: Int = 0,
    @ColumnInfo(name = "favor_b_to_a", defaultValue = "0")
    val favorBToA: Int = 0,
    @ColumnInfo(name = "respect_b_to_a", defaultValue = "0")
    val respectBToA: Int = 0,
    @ColumnInfo(name = "gratitude_b_to_a", defaultValue = "0")
    val gratitudeBToA: Int = 0,
    @ColumnInfo(name = "approval_b_to_a", defaultValue = "0")
    val approvalBToA: Int = 0,
    @ColumnInfo(name = "battle_compat")
    val battleCompat: Int = 0,
    @ColumnInfo(name = "social_compat")
    val socialCompat: Int = 0,
    @ColumnInfo(name = "stage_a_to_b", defaultValue = "'NONE'")
    val stageAToB: RelationStage = RelationStage.NONE,
    @ColumnInfo(name = "stage_b_to_a", defaultValue = "'NONE'")
    val stageBToA: RelationStage = RelationStage.NONE,
    @ColumnInfo(name = "last_interaction_day")
    val lastInteractionDay: Int = 0,
    @ColumnInfo(name = "cooldown_until_month_index")
    val cooldownUntilMonthIndex: Int = 0,
    @ColumnInfo(name = "is_reverted")
    val isReverted: Boolean = false,
) {
    val totalRelationPoints: Int
        get() = favor + respect + gratitude + approval

    val totalRelationPointsBToA: Int
        get() = favorBToA + respectBToA + gratitudeBToA + approvalBToA
}
