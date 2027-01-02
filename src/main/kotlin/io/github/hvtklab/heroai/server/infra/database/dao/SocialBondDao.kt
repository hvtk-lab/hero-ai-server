package io.github.hvtklab.heroai.server.infra.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import androidx.room3.Transaction
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.domain.social.model.priorityRank
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity

@Dao
interface SocialBondDao {
    @Insert
    suspend fun insert(bond: SocialBondEntity): Long

    @Insert
    suspend fun insertAll(bonds: List<SocialBondEntity>): List<Long>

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

    @Query(
        "UPDATE social_bonds SET native_confirmed_game_day = NULL " +
            "WHERE campaign_key = :campaignKey AND native_confirmed_game_day > :cutoffGameDay",
    )
    suspend fun clearNativeConfirmedAfter(campaignKey: String, cutoffGameDay: Int)

    @Query(
        "UPDATE social_bonds SET native_confirmed_game_day = :confirmedDay " +
            "WHERE id = :id AND is_reverted = 0 AND status = 'ACTIVE' " +
            "AND source = 'SIMULATION' AND native_confirmed_game_day IS NULL",
    )
    suspend fun markNativeConfirmed(id: Long, confirmedDay: Int): Int

    @Query(
        "SELECT * FROM social_bonds " +
            "WHERE campaign_key = :campaignKey AND is_reverted = 0 " +
            "AND status = 'ENDED' AND ended_day > :cutoffGameDay " +
            "AND started_day <= :cutoffGameDay " +
            "ORDER BY started_day ASC, id ASC",
    )
    suspend fun findEndedAfter(campaignKey: String, cutoffGameDay: Int): List<SocialBondEntity>

    @Query(
        "UPDATE social_bonds SET status = :status, end_reason = NULL, ended_day = NULL " +
            "WHERE id = :id AND is_reverted = 0 AND status = 'ENDED'",
    )
    suspend fun reopenRowAs(id: Long, status: SocialBondStatus): Int

    /**
     * Reopens non-reverted episodes that ended after [cutoffGameDay], restoring `LEGACY` rows back
     * to `UNVERIFIED` (never falsely promoting them to `ACTIVE`) and guaranteeing at most one
     * non-reverted `ACTIVE` row per canonical pair even when multiple ended episodes reopen.
     */
    @Transaction
    suspend fun reopenEndedAfter(campaignKey: String, cutoffGameDay: Int) {
        val candidates = findEndedAfter(campaignKey, cutoffGameDay)
        if (candidates.isEmpty()) return

        val existingActivePairs = findActiveByCampaign(campaignKey)
            .mapTo(hashSetOf()) { it.heroAId to it.heroBId }

        val byPair = candidates.groupBy { it.heroAId to it.heroBId }
        for ((pairKey, rows) in byPair) {
            for (legacy in rows.filter { it.source == SocialBondSource.LEGACY }) {
                reopenRowAs(legacy.id, SocialBondStatus.UNVERIFIED)
            }
            if (pairKey in existingActivePairs) continue
            val winner = rows
                .filter { it.source != SocialBondSource.LEGACY }
                .maxWithOrNull(
                    compareBy<SocialBondEntity> { it.bondType.priorityRank() }
                        .thenBy {
                            when (it.source) {
                                SocialBondSource.NATIVE -> 2
                                SocialBondSource.SIMULATION -> 1
                                SocialBondSource.LEGACY -> 0
                            }
                        }
                        .thenBy { it.startedDay }
                        .thenBy { it.id },
                ) ?: continue
            reopenRowAs(winner.id, SocialBondStatus.ACTIVE)
            existingActivePairs += pairKey
        }
    }

    /**
     * Atomic rewind: reverts future rows first, clears future native confirmations (D23),
     * and safely reopens eligible ended episodes (F1).
     */
    @Transaction
    suspend fun rewindTo(campaignKey: String, cutoffGameDay: Int) {
        markRevertedAfter(campaignKey, cutoffGameDay)
        clearNativeConfirmedAfter(campaignKey, cutoffGameDay)
        reopenEndedAfter(campaignKey, cutoffGameDay)
    }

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
