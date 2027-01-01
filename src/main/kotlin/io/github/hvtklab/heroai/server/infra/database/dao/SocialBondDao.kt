package io.github.hvtklab.heroai.server.infra.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import androidx.room3.Transaction
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity

@Dao
interface SocialBondDao {
    @Insert
    suspend fun insert(bond: SocialBondEntity): Long

    @Insert
    suspend fun insertAll(bonds: List<SocialBondEntity>)

    @Query(
        "SELECT * FROM social_bonds " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 AND status = 'ACTIVE' " +
            "ORDER BY started_day ASC, id ASC",
    )
    suspend fun findActiveByCampaign(campaignKey: String): List<SocialBondEntity>

    @Query(
        "SELECT * FROM social_bonds " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 AND status IN ('ACTIVE', 'UNVERIFIED') " +
            "ORDER BY started_day ASC, id ASC",
    )
    suspend fun findEffectiveOrUnverifiedByCampaign(campaignKey: String): List<SocialBondEntity>

    @Query(
        "SELECT * FROM social_bonds " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 " +
            "ORDER BY started_day ASC, id ASC",
    )
    suspend fun findAllByCampaign(campaignKey: String): List<SocialBondEntity>

    @Query(
        "SELECT * FROM social_bonds " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 " +
            "AND (hero_a_id = :heroId OR hero_b_id = :heroId) " +
            "ORDER BY started_day ASC, id ASC",
    )
    suspend fun findByHero(campaignKey: String, heroId: String): List<SocialBondEntity>

    @Query(
        "SELECT * FROM social_bonds " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 " +
            "AND hero_a_id = :heroAId AND hero_b_id = :heroBId " +
            "ORDER BY started_day ASC, id ASC",
    )
    suspend fun findByPair(campaignKey: String, heroAId: String, heroBId: String): List<SocialBondEntity>

    @Query(
        "UPDATE social_bonds SET status = 'ENDED', end_reason = :endReason, ended_day = :endedDay " +
            "WHERE id = :id AND status IN ('ACTIVE', 'UNVERIFIED') AND is_reverted = 0",
    )
    suspend fun markEnded(id: Long, endReason: SocialBondEndReason, endedDay: Int): Int

    @Query(
        "UPDATE social_bonds SET is_reverted = 1 " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 AND started_day > :cutoffGameDay",
    )
    suspend fun markRevertedAfter(campaignKey: String, cutoffGameDay: Int)

    /**
     * Reopens non-reverted episodes that ended after [cutoffGameDay], restoring `LEGACY` rows back
     * to `UNVERIFIED` (never falsely promoting them to `ACTIVE`).
     */
    @Query(
        "UPDATE social_bonds SET " +
            "status = CASE WHEN source = 'LEGACY' THEN 'UNVERIFIED' ELSE 'ACTIVE' END, " +
            "end_reason = NULL, ended_day = NULL " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 " +
            "AND status = 'ENDED' AND ended_day > :cutoffGameDay " +
            "AND (source = 'LEGACY' OR NOT EXISTS (" +
            "  SELECT 1 FROM social_bonds active " +
            "  WHERE active.campaign_key = social_bonds.campaign_key " +
            "    AND active.hero_a_id = social_bonds.hero_a_id " +
            "    AND active.hero_b_id = social_bonds.hero_b_id " +
            "    AND active.is_reverted = 0 " +
            "    AND active.status = 'ACTIVE'" +
            "))",
    )
    suspend fun reopenEndedAfter(campaignKey: String, cutoffGameDay: Int)

    @Transaction
    suspend fun replacePairEpisode(
        endingId: Long?,
        endReason: SocialBondEndReason?,
        day: Int,
        replacement: SocialBondEntity,
    ): Long {
        if (endingId != null && endReason != null) {
            markEnded(endingId, endReason, day)
        }
        return insert(replacement)
    }

    @Query(
        "SELECT COUNT(*) FROM (" +
            "  SELECT 1 FROM social_bonds " +
            "  WHERE campaign_key = :campaignKey AND is_reverted = 0 AND status = 'ACTIVE' " +
            "  GROUP BY hero_a_id, hero_b_id " +
            "  HAVING COUNT(*) > 1" +
            ")",
    )
    suspend fun countDuplicateActivePairs(campaignKey: String): Int
}
