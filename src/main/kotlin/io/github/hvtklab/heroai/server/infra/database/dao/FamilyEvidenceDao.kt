package io.github.hvtklab.heroai.server.infra.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import androidx.room3.Transaction
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity

data class FamilyEvidenceSnapshot(
    val edges: List<FamilyEvidenceEdgeEntity>,
    val coverage: List<FamilyEvidenceCoverageEntity>,
)

@Dao
interface FamilyEvidenceDao {
    /** Both reads must see the same campaign state even if ingestion or rewind commits concurrently. */
    @Transaction
    suspend fun snapshotAt(campaignKey: String, day: Int): FamilyEvidenceSnapshot =
        FamilyEvidenceSnapshot(findEdgesAt(campaignKey, day), findLatestCoverageAt(campaignKey, day))

    @Insert
    suspend fun insertEdges(edges: List<FamilyEvidenceEdgeEntity>)

    @Insert
    suspend fun insertCoverage(rows: List<FamilyEvidenceCoverageEntity>)

    @Query(
        """SELECT * FROM family_evidence_edges
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND ended_day IS NULL
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findActiveEdgesByCampaign(campaignKey: String): List<FamilyEvidenceEdgeEntity>

    @Query(
        """SELECT * FROM family_evidence_edges
            WHERE campaign_key = :campaignKey AND is_reverted = 0
              AND observed_day <= :day AND (ended_day IS NULL OR ended_day > :day)
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findEdgesAt(campaignKey: String, day: Int): List<FamilyEvidenceEdgeEntity>

    @Query(
        """SELECT * FROM family_evidence_edges
            WHERE campaign_key = :campaignKey AND owner_id = :ownerId AND is_reverted = 0 AND ended_day IS NULL
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findActiveEdgesByOwner(campaignKey: String, ownerId: String): List<FamilyEvidenceEdgeEntity>

    @Query(
        """SELECT * FROM family_evidence_edges
            WHERE campaign_key = :campaignKey AND target_id = :targetId AND is_reverted = 0 AND ended_day IS NULL
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findActiveEdgesByTarget(campaignKey: String, targetId: String): List<FamilyEvidenceEdgeEntity>

    @Query(
        """SELECT * FROM family_evidence_edges
            WHERE campaign_key = :campaignKey AND owner_id = :ownerId AND is_reverted = 0
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findEdgeHistoryByOwner(campaignKey: String, ownerId: String): List<FamilyEvidenceEdgeEntity>

    @Query(
        """SELECT * FROM family_evidence_coverage WHERE id IN (
            SELECT id FROM (
                SELECT id, ROW_NUMBER() OVER (
                    PARTITION BY owner_id, source, slot
                    ORDER BY observed_day DESC, id DESC
                ) AS position
                FROM family_evidence_coverage
                WHERE campaign_key = :campaignKey AND is_reverted = 0 AND observed_day <= :day
            ) WHERE position = 1
        )""",
    )
    suspend fun findLatestCoverageAt(campaignKey: String, day: Int): List<FamilyEvidenceCoverageEntity>

    @Query(
        """SELECT * FROM family_evidence_coverage
            WHERE campaign_key = :campaignKey AND owner_id = :ownerId AND is_reverted = 0
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findCoverageHistoryByOwner(campaignKey: String, ownerId: String): List<FamilyEvidenceCoverageEntity>

    @Query(
        """UPDATE family_evidence_edges SET ended_day = :endedDay
            WHERE id IN (:ids) AND is_reverted = 0 AND ended_day IS NULL""",
    )
    suspend fun markEdgesEnded(ids: List<Long>, endedDay: Int)

    @Query(
        """UPDATE family_evidence_edges SET is_reverted = 1
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND observed_day > :day""",
    )
    suspend fun markEdgesRevertedAfter(campaignKey: String, day: Int)

    @Query(
        """UPDATE family_evidence_edges SET ended_day = NULL
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND ended_day > :day""",
    )
    suspend fun reopenEndedEdgesAfter(campaignKey: String, day: Int)

    @Query(
        """UPDATE family_evidence_coverage SET is_reverted = 1
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND observed_day > :day""",
    )
    suspend fun markCoverageRevertedAfter(campaignKey: String, day: Int)

    suspend fun markRevertedAfter(campaignKey: String, day: Int) {
        markEdgesRevertedAfter(campaignKey, day)
        reopenEndedEdgesAfter(campaignKey, day)
        markCoverageRevertedAfter(campaignKey, day)
    }
}
