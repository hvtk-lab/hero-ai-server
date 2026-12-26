package io.github.hvtklab.heroai.server.infra.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryParticipantEntity

@Dao
interface MemoryDao {
    @Insert
    suspend fun insert(memory: MemoryEntity): Long

    @Insert
    suspend fun insertAll(memories: List<MemoryEntity>): List<Long>

    @Insert
    suspend fun insertParticipants(participants: List<MemoryParticipantEntity>)

    /**
     * Rewind by the snapshot that produced each entry, even if the displayed date is earlier.
     */
    @Query(
        "UPDATE memories SET is_reverted = 1 " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 " +
            "AND COALESCE(recorded_game_day, game_day) > :cutoffGameDay",
    )
    suspend fun markRevertedAfter(campaignKey: String, cutoffGameDay: Int)

    /**
     * Complexity: Time `O(log M + K_c log K_c)`, Space `O(K_c)` where `K_c` = active memories in campaign.
     */
    @Query(
        "SELECT * FROM memories " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 " +
            "ORDER BY game_day DESC, id DESC",
    )
    suspend fun findActiveByCampaign(campaignKey: String): List<MemoryEntity>

    @Query(
        "SELECT * FROM memories WHERE campaign_key = :campaignKey AND is_reverted = 0 " +
            "AND category IN ('SOCIAL', 'BATTLE', 'ROMANCE', 'MILESTONE', 'CONFLICT') " +
            "ORDER BY game_day DESC, id DESC LIMIT :limit",
    )
    suspend fun findRecentSocial(campaignKey: String, limit: Int): List<MemoryEntity>

    @Query(
        "SELECT * FROM memories WHERE campaign_key = :campaignKey AND is_reverted = 0 " +
            "AND category = :category " +
            "ORDER BY game_day DESC, id DESC LIMIT :limit",
    )
    suspend fun findRecentSocialByCategory(campaignKey: String, category: MemoryCategory, limit: Int): List<MemoryEntity>

    @Query(
        "SELECT m.* FROM memories m WHERE m.campaign_key = :campaignKey AND m.is_reverted = 0 " +
            "AND m.category IN ('SOCIAL', 'BATTLE', 'ROMANCE', 'MILESTONE', 'CONFLICT') " +
            "AND EXISTS (SELECT 1 FROM memory_participants mp WHERE mp.memory_id = m.id AND mp.hero_id IN (:participantIds)) " +
            "ORDER BY m.game_day DESC, m.id DESC LIMIT :limit",
    )
    suspend fun findRecentSocialByParticipants(campaignKey: String, participantIds: List<String>, limit: Int): List<MemoryEntity>

    @Query(
        "SELECT m.* FROM memories m WHERE m.campaign_key = :campaignKey AND m.is_reverted = 0 " +
            "AND m.category = :category " +
            "AND EXISTS (SELECT 1 FROM memory_participants mp WHERE mp.memory_id = m.id AND mp.hero_id IN (:participantIds)) " +
            "ORDER BY m.game_day DESC, m.id DESC LIMIT :limit",
    )
    suspend fun findRecentSocialByParticipantsAndCategory(
        campaignKey: String,
        participantIds: List<String>,
        category: MemoryCategory,
        limit: Int,
    ): List<MemoryEntity>

    /**
     * Complexity: Time `O(log P + K_h log K_h)`, Space `O(K_h)` joining `memory_participants` for [heroId].
     */
    @Query(
        "SELECT m.* FROM memories m " +
            "JOIN memory_participants mp ON m.id = mp.memory_id " +
            "WHERE m.campaign_key = :campaignKey AND m.is_reverted = 0 AND mp.hero_id = :heroId " +
            "ORDER BY m.game_day DESC, m.id DESC",
    )
    suspend fun findActiveByHero(campaignKey: String, heroId: String): List<MemoryEntity>

    /**
     * Complexity: Time `O(log M)` indexed count scan.
     */
    @Query(
        "SELECT COUNT(*) FROM memories " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0",
    )
    suspend fun countActiveByCampaign(campaignKey: String): Long

    /**
     * Complexity: Time `O(T_hits + H log H)`, Space `O(H)` where `T_hits` = FTS5 posting list scan and `H` = matched active rows.
     */
    @Query(
        "SELECT m.* FROM memories m " +
            "JOIN memories_fts fts ON m.rowid = fts.rowid " +
            "WHERE m.campaign_key = :campaignKey AND m.is_reverted = 0 AND memories_fts MATCH :ftsQuery " +
            "ORDER BY m.game_day DESC, m.id DESC",
    )
    suspend fun searchActiveFts(campaignKey: String, ftsQuery: String): List<MemoryEntity>
}
