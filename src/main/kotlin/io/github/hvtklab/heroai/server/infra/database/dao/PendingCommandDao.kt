package io.github.hvtklab.heroai.server.infra.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import io.github.hvtklab.heroai.server.infra.database.entity.PendingCommandEntity

@Dao
interface PendingCommandDao {
    @Query("UPDATE pending_commands SET payload_json = :payload WHERE id = :id AND campaign_key = :key AND is_reverted = 0")
    suspend fun recordRefusal(key: String, id: Long, payload: String)

    @Query("SELECT * FROM pending_commands WHERE campaign_key = :key AND acked = 1 AND is_reverted = 0 " +
        "AND payload_json LIKE '%_refused%'")
    suspend fun refusedRepairs(key: String): List<PendingCommandEntity>

    @Insert
    suspend fun insertAll(commands: List<PendingCommandEntity>)

    @Query(
        "SELECT * FROM pending_commands " +
            "WHERE campaign_key = :campaignKey AND acked = 0 AND is_reverted = 0 " +
            "ORDER BY id ASC",
    )
    suspend fun findUnacked(campaignKey: String): List<PendingCommandEntity>

    @Query(
        "UPDATE pending_commands SET acked = 1, applied_game_day = :appliedGameDay " +
            "WHERE campaign_key = :campaignKey AND command_id IN (:commandIds) AND acked = 0 " +
            "AND is_reverted = 0 AND (:appliedGameDay IS NULL OR game_day <= :appliedGameDay)",
    )
    suspend fun markAcked(campaignKey: String, commandIds: List<String>, appliedGameDay: Int? = null): Int

    @Query(
        "UPDATE pending_commands SET acked = 0, applied_game_day = NULL " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 AND applied_game_day > :cutoffGameDay",
    )
    suspend fun reopenAppliedAfter(campaignKey: String, cutoffGameDay: Int)

    @Query(
        "UPDATE pending_commands SET is_reverted = 1 " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 AND game_day > :cutoffGameDay",
    )
    suspend fun markRevertedAfter(campaignKey: String, cutoffGameDay: Int)
}
