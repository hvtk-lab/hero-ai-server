package io.github.hvtklab.heroai.server.infra.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity

@Dao
interface RelationshipDao {
    @Upsert
    suspend fun upsert(relationship: RelationshipEntity)

    @Upsert
    suspend fun upsertAll(relationships: List<RelationshipEntity>)

    /**
     * Finds the latest non-reverted snapshot for one canonical pair via B-Tree index seek.
     *
     * Complexity: Time `O(log R)`, Space `O(1)` where `R` is total rows in `relationships`.
     */
    @Query(
        "SELECT * FROM relationships " +
            "WHERE campaign_key = :campaignKey " +
            "AND hero_a_id = :heroAId " +
            "AND hero_b_id = :heroBId " +
            "AND is_reverted = 0 " +
            "ORDER BY game_day DESC " +
            "LIMIT 1",
    )
    suspend fun findActivePair(
        campaignKey: String,
        heroAId: String,
        heroBId: String,
    ): RelationshipEntity?

    /**
     * Loads the latest non-reverted snapshot per pair for a campaign, sorted by highest directional total.
     *
     * Complexity: Time `O(R_c log R_c)`, Space `O(R_c)` due to grouping and sorting `R_c` active campaign rows.
     */
    @Query(
        "SELECT r.* FROM relationships r " +
            "INNER JOIN (" +
            "  SELECT hero_a_id, hero_b_id, MAX(game_day) AS max_game_day " +
            "  FROM relationships " +
            "  WHERE campaign_key = :campaignKey AND is_reverted = 0 " +
            "  AND (:participant IS NULL OR hero_a_id = :participant OR hero_b_id = :participant) " +
            "  GROUP BY hero_a_id, hero_b_id" +
            ") latest " +
            "ON r.campaign_key = :campaignKey " +
            "AND r.hero_a_id = latest.hero_a_id " +
            "AND r.hero_b_id = latest.hero_b_id " +
            "AND r.game_day = latest.max_game_day " +
            "AND r.is_reverted = 0 " +
            "ORDER BY MAX(r.favor + r.respect + r.gratitude + r.approval, " +
            "             r.favor_b_to_a + r.respect_b_to_a + r.gratitude_b_to_a + r.approval_b_to_a) DESC, " +
            "r.hero_a_id ASC, r.hero_b_id ASC " +
            "LIMIT :limit",
    )
    suspend fun findActiveByCampaign(campaignKey: String, limit: Int = -1, participant: String? = null): List<RelationshipEntity>

    /**
     * Loads the latest non-reverted known (non-stranger) snapshot per pair involving [heroId],
     * sorted by total relation points descending.
     *
     * Complexity: Time `O(R_c log R_c)`, Space `O(R_h)` due to grouping campaign rows and sorting [heroId] rows.
     */
    @Query(
        "SELECT r.* FROM relationships r " +
            "INNER JOIN (" +
            "  SELECT hero_a_id, hero_b_id, MAX(game_day) AS max_game_day " +
            "  FROM relationships " +
            "  WHERE campaign_key = :campaignKey AND is_reverted = 0 " +
            "  AND (hero_a_id = :heroId OR hero_b_id = :heroId) " +
            "  GROUP BY hero_a_id, hero_b_id" +
            ") latest " +
            "ON r.campaign_key = :campaignKey " +
            "AND r.hero_a_id = latest.hero_a_id " +
            "AND r.hero_b_id = latest.hero_b_id " +
            "AND r.game_day = latest.max_game_day " +
            "AND r.is_reverted = 0 " +
            "WHERE r.special_role IS NOT NULL " +
            "OR r.stage_a_to_b != 'NONE' " +
            "OR r.stage_b_to_a != 'NONE' " +
            "OR (r.favor + r.respect + r.gratitude + r.approval) >= 100 " +
            "OR (r.favor + r.respect + r.gratitude + r.approval) <= -50 " +
            "OR (r.favor_b_to_a + r.respect_b_to_a + r.gratitude_b_to_a + r.approval_b_to_a) >= 100 " +
            "OR (r.favor_b_to_a + r.respect_b_to_a + r.gratitude_b_to_a + r.approval_b_to_a) <= -50 " +
            "ORDER BY MAX(r.favor + r.respect + r.gratitude + r.approval, " +
            "             r.favor_b_to_a + r.respect_b_to_a + r.gratitude_b_to_a + r.approval_b_to_a) DESC, " +
            "r.hero_a_id ASC, r.hero_b_id ASC",
    )
    suspend fun findActiveByHero(campaignKey: String, heroId: String): List<RelationshipEntity>

    /**
     * Soft-reverts all active snapshots strictly after [cutoffGameDay].
     *
     * Complexity: Time `O(log R + K)` via `(campaign_key, is_reverted, game_day)` index range update, where `K` = reverted rows.
     */
    @Query(
        "UPDATE relationships SET is_reverted = 1 " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 AND game_day > :cutoffGameDay",
    )
    suspend fun markRevertedAfter(campaignKey: String, cutoffGameDay: Int)
}
