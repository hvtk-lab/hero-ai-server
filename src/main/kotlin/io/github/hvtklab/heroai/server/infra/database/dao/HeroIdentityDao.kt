package io.github.hvtklab.heroai.server.infra.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import androidx.room3.Transaction
import io.github.hvtklab.heroai.server.infra.database.entity.HeroIdentityAliasEntity
import io.github.hvtklab.heroai.server.infra.database.entity.HeroIdentityCoverageEntity

/** Atomic cutoff snapshot of active non-reverted hero identity aliases and latest read coverage. */
data class HeroIdentitySnapshot(
    val aliases: List<HeroIdentityAliasEntity>,
    val latestCoverage: HeroIdentityCoverageEntity?,
)

@Dao
interface HeroIdentityDao {
    @Insert
    suspend fun insertAliases(rows: List<HeroIdentityAliasEntity>)

    @Insert
    suspend fun insertCoverage(row: HeroIdentityCoverageEntity)

    @Query(
        """SELECT * FROM hero_identity_aliases
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND ended_day IS NULL
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findActiveAliases(campaignKey: String): List<HeroIdentityAliasEntity>

    @Query(
        """SELECT * FROM hero_identity_aliases
            WHERE campaign_key = :campaignKey AND is_reverted = 0
              AND observed_day <= :day AND (ended_day IS NULL OR ended_day > :day)
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findAliasesAt(campaignKey: String, day: Int): List<HeroIdentityAliasEntity>

    @Query(
        """SELECT * FROM hero_identity_coverage
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND observed_day <= :day
            ORDER BY observed_day DESC, id DESC
            LIMIT 1""",
    )
    suspend fun findLatestCoverageAt(campaignKey: String, day: Int): HeroIdentityCoverageEntity?

    @Query(
        """UPDATE hero_identity_aliases SET ended_day = :endedDay
            WHERE id IN (:ids) AND is_reverted = 0 AND ended_day IS NULL""",
    )
    suspend fun markAliasesEnded(ids: List<Long>, endedDay: Int)

    @Query(
        """UPDATE hero_identity_aliases SET is_reverted = 1
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND observed_day > :day""",
    )
    suspend fun markAliasesRevertedAfter(campaignKey: String, day: Int)

    @Query(
        """UPDATE hero_identity_aliases SET ended_day = NULL
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND ended_day > :day""",
    )
    suspend fun reopenEndedAliasesAfter(campaignKey: String, day: Int)

    @Query(
        """UPDATE hero_identity_coverage SET is_reverted = 1
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND observed_day > :day""",
    )
    suspend fun markCoverageRevertedAfter(campaignKey: String, day: Int)

    @Transaction
    suspend fun snapshotAt(campaignKey: String, day: Int): HeroIdentitySnapshot =
        HeroIdentitySnapshot(
            aliases = findAliasesAt(campaignKey, day),
            latestCoverage = findLatestCoverageAt(campaignKey, day),
        )

    @Transaction
    suspend fun markRevertedAfter(campaignKey: String, day: Int) {
        markAliasesRevertedAfter(campaignKey, day)
        reopenEndedAliasesAfter(campaignKey, day)
        markCoverageRevertedAfter(campaignKey, day)
    }
}
