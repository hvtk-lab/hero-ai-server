package io.github.hvtklab.heroai.server.infra.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import io.github.hvtklab.heroai.server.domain.social.model.RelationType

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
    @ColumnInfo(name = "battle_compat")
    val battleCompat: Int = 0,
    @ColumnInfo(name = "social_compat")
    val socialCompat: Int = 0,
    @ColumnInfo(name = "relation_type")
    val relationType: RelationType = RelationType.STRANGER,
    @ColumnInfo(name = "last_interaction_day")
    val lastInteractionDay: Int = 0,
    @ColumnInfo(name = "cooldown_until_month_index")
    val cooldownUntilMonthIndex: Int = 0,
    @ColumnInfo(name = "is_reverted")
    val isReverted: Boolean = false,
) {
    val totalRelationPoints: Int
        get() = favor + respect + gratitude + approval
}
