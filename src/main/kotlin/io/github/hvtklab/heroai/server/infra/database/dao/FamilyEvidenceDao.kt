package io.github.hvtklab.heroai.server.infra.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEntity

@Dao
interface FamilyEvidenceDao {
    @Insert
    suspend fun insertAll(rows: List<FamilyEvidenceEntity>)

    @Query(
        """SELECT * FROM family_evidence WHERE id IN (
            SELECT id FROM (
                SELECT id, ROW_NUMBER() OVER (PARTITION BY owner_id ORDER BY observed_day DESC, id DESC) AS position
                FROM family_evidence
                WHERE campaign_key = :campaignKey AND is_reverted = 0 AND observed_day <= :day
            ) WHERE position = 1
        )""",
    )
    suspend fun latestAt(campaignKey: String, day: Int): List<FamilyEvidenceEntity>

    @Query(
        """SELECT * FROM family_evidence
            WHERE campaign_key = :campaignKey AND owner_id = :ownerId AND is_reverted = 0
            ORDER BY observed_day, id""",
    )
    suspend fun history(campaignKey: String, ownerId: String): List<FamilyEvidenceEntity>

    @Query(
        """UPDATE family_evidence SET is_reverted = 1
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND observed_day > :day""",
    )
    suspend fun markRevertedAfter(campaignKey: String, day: Int)
}
