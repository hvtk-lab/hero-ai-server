package io.github.hvtklab.heroai.server.infra.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import androidx.room3.Upsert
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationEndReason
import io.github.hvtklab.heroai.server.infra.database.entity.SpecialRelationEntity

@Dao
interface SpecialRelationDao {
    @Insert
    suspend fun insert(relation: SpecialRelationEntity): Long

    @Insert
    suspend fun insertAll(relations: List<SpecialRelationEntity>)

    @Upsert
    suspend fun upsertAll(relations: List<SpecialRelationEntity>)

    @Query(
        "SELECT * FROM special_relations " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 AND status = 'ACTIVE' " +
            "ORDER BY started_day ASC, id ASC",
    )
    suspend fun findActiveByCampaign(campaignKey: String): List<SpecialRelationEntity>

    @Query(
        "SELECT * FROM special_relations " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 " +
            "ORDER BY started_day ASC, id ASC",
    )
    suspend fun findAllByCampaign(campaignKey: String): List<SpecialRelationEntity>

    @Query(
        "SELECT * FROM special_relations " +
            "WHERE campaign_key = :campaignKey AND owner_id = :ownerId AND is_reverted = 0 " +
            "ORDER BY started_day ASC, id ASC",
    )
    suspend fun findByOwner(campaignKey: String, ownerId: String): List<SpecialRelationEntity>

    @Query(
        "SELECT COUNT(*) FROM special_relations " +
            "WHERE campaign_key = :campaignKey AND owner_id = :ownerId AND role = :role AND is_reverted = 0",
    )
    suspend fun countByOwnerAndRole(
        campaignKey: String,
        ownerId: String,
        role: SpecialRelationType,
    ): Int

    @Query(
        "UPDATE special_relations SET status = 'ENDED', end_reason = :endReason, ended_day = :endedDay " +
            "WHERE id = :id AND status = 'ACTIVE' AND is_reverted = 0",
    )
    suspend fun markEnded(id: Long, endReason: SpecialRelationEndReason, endedDay: Int)

    @Query(
        "UPDATE special_relations SET is_reverted = 1 " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 AND started_day > :cutoffGameDay",
    )
    suspend fun markRevertedAfter(campaignKey: String, cutoffGameDay: Int)

    @Query(
        "UPDATE special_relations SET status = 'ACTIVE', end_reason = NULL, ended_day = NULL " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 AND status = 'ENDED' AND ended_day > :cutoffGameDay",
    )
    suspend fun reopenEndedAfter(campaignKey: String, cutoffGameDay: Int)
}
