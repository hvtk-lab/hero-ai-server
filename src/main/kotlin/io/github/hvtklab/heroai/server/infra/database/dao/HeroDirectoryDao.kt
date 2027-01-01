package io.github.hvtklab.heroai.server.infra.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import io.github.hvtklab.heroai.server.infra.database.entity.HeroDirectoryEntity

@Dao
interface HeroDirectoryDao {
    @Insert
    suspend fun insertAll(rows: List<HeroDirectoryEntity>)

    /** Latest non-reverted directory entry per real hero at or before [day]. */
    @Query(
        """SELECT * FROM hero_directory WHERE id IN (
            SELECT id FROM (
                SELECT id, ROW_NUMBER() OVER (
                    PARTITION BY hero_id
                    ORDER BY observed_day DESC, id DESC
                ) AS position
                FROM hero_directory
                WHERE campaign_key = :campaignKey AND is_reverted = 0 AND observed_day <= :day
            ) WHERE position = 1
        )""",
    )
    suspend fun findLatestAt(campaignKey: String, day: Int): List<HeroDirectoryEntity>

    @Query(
        """UPDATE hero_directory SET is_reverted = 1
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND observed_day > :day""",
    )
    suspend fun markRevertedAfter(campaignKey: String, day: Int)
}
