package io.github.hvtklab.heroai.server.infra.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import androidx.room3.Transaction
import io.github.hvtklab.heroai.server.infra.database.entity.BondEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.BondEvidenceEdgeEntity

/** Atomic cutoff snapshot of non-reverted directed bond evidence edges and latest coverage. */
data class BondEvidenceSnapshot(
    val edges: List<BondEvidenceEdgeEntity>,
    val coverage: List<BondEvidenceCoverageEntity>,
)

@Dao
interface BondEvidenceDao {
    @Insert
    suspend fun insertEdges(edges: List<BondEvidenceEdgeEntity>)

    @Insert
    suspend fun insertCoverage(rows: List<BondEvidenceCoverageEntity>)

    @Query(
        """SELECT * FROM bond_evidence_edges
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND ended_day IS NULL
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findActiveEdgesByCampaign(campaignKey: String): List<BondEvidenceEdgeEntity>

    @Query(
        """SELECT * FROM bond_evidence_edges
            WHERE campaign_key = :campaignKey AND is_reverted = 0
              AND observed_day <= :day AND (ended_day IS NULL OR ended_day > :day)
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findEdgesAt(campaignKey: String, day: Int): List<BondEvidenceEdgeEntity>

    @Query(
        """SELECT * FROM bond_evidence_edges
            WHERE id IN (
                SELECT id FROM bond_evidence_edges
                WHERE campaign_key = :campaignKey AND owner_id = :heroId AND is_reverted = 0
                  AND observed_day <= :day AND (ended_day IS NULL OR ended_day > :day)
                UNION
                SELECT id FROM bond_evidence_edges
                WHERE campaign_key = :campaignKey AND target_id = :heroId AND is_reverted = 0
                  AND observed_day <= :day AND (ended_day IS NULL OR ended_day > :day)
            )
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findEdgesByHeroAt(campaignKey: String, heroId: String, day: Int): List<BondEvidenceEdgeEntity>

    @Query(
        """SELECT * FROM bond_evidence_edges
            WHERE campaign_key = :campaignKey AND owner_id = :ownerId AND is_reverted = 0
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findEdgeHistoryByOwner(campaignKey: String, ownerId: String): List<BondEvidenceEdgeEntity>

    @Query(
        """SELECT * FROM bond_evidence_coverage WHERE id IN (
            SELECT id FROM (
                SELECT id, ROW_NUMBER() OVER (
                    PARTITION BY owner_id, source, slot
                    ORDER BY observed_day DESC, id DESC
                ) AS position
                FROM bond_evidence_coverage
                WHERE campaign_key = :campaignKey AND is_reverted = 0 AND observed_day <= :day
            ) WHERE position = 1
        )""",
    )
    suspend fun findLatestCoverageAt(campaignKey: String, day: Int): List<BondEvidenceCoverageEntity>

    @Query(
        """SELECT * FROM bond_evidence_coverage
            WHERE campaign_key = :campaignKey AND owner_id = :ownerId AND is_reverted = 0
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findCoverageHistoryByOwner(campaignKey: String, ownerId: String): List<BondEvidenceCoverageEntity>

    @Query(
        """UPDATE bond_evidence_edges SET ended_day = :endedDay
            WHERE id IN (:ids) AND is_reverted = 0 AND ended_day IS NULL""",
    )
    suspend fun markEdgesEnded(ids: List<Long>, endedDay: Int)

    @Query(
        """UPDATE bond_evidence_edges SET is_reverted = 1
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND observed_day > :day""",
    )
    suspend fun markEdgesRevertedAfter(campaignKey: String, day: Int)

    @Query(
        """UPDATE bond_evidence_edges SET ended_day = NULL
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND ended_day > :day""",
    )
    suspend fun reopenEndedEdgesAfter(campaignKey: String, day: Int)

    @Query(
        """UPDATE bond_evidence_coverage SET is_reverted = 1
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND observed_day > :day""",
    )
    suspend fun markCoverageRevertedAfter(campaignKey: String, day: Int)

    @Transaction
    suspend fun snapshotAt(campaignKey: String, day: Int): BondEvidenceSnapshot =
        BondEvidenceSnapshot(
            edges = findEdgesAt(campaignKey, day),
            coverage = findLatestCoverageAt(campaignKey, day),
        )

    @Transaction
    suspend fun markRevertedAfter(campaignKey: String, day: Int) {
        markEdgesRevertedAfter(campaignKey, day)
        reopenEndedEdgesAfter(campaignKey, day)
        markCoverageRevertedAfter(campaignKey, day)
    }
}
