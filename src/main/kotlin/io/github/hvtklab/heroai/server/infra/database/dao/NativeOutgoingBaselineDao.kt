package io.github.hvtklab.heroai.server.infra.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import io.github.hvtklab.heroai.server.infra.database.entity.NativeOutgoingBaselineEntity

@Dao
interface NativeOutgoingBaselineDao {
    @Query(
        "SELECT * FROM native_outgoing_baselines " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0",
    )
    suspend fun findActiveByCampaign(campaignKey: String): List<NativeOutgoingBaselineEntity>

    @Query("SELECT * FROM native_outgoing_baselines WHERE campaign_key = :campaignKey")
    suspend fun findByCampaign(campaignKey: String): List<NativeOutgoingBaselineEntity>

    @Query(
        "UPDATE native_outgoing_baselines SET is_reverted = 1 " +
            "WHERE campaign_key = :campaignKey AND owner_id = :ownerId AND partner_id = :partnerId",
    )
    suspend fun invalidate(campaignKey: String, ownerId: String, partnerId: String)

    @Upsert
    suspend fun upsertAll(rows: List<NativeOutgoingBaselineEntity>)

    @Query(
        "UPDATE native_outgoing_baselines SET is_reverted = 1 " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 AND updated_day > :cutoffGameDay",
    )
    suspend fun markRevertedAfter(campaignKey: String, cutoffGameDay: Int)
}
