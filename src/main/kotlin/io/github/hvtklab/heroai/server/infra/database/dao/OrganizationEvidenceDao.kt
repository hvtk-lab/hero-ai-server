package io.github.hvtklab.heroai.server.infra.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import androidx.room3.Transaction
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceEdgeEntity

/** Atomic cutoff snapshot of non-reverted organization edges and latest coverage. */
data class OrganizationEvidenceSnapshot(
    val edges: List<OrganizationEvidenceEdgeEntity>,
    val coverage: List<OrganizationEvidenceCoverageEntity>,
)

@Dao
interface OrganizationEvidenceDao {
    @Insert
    suspend fun insertEdges(edges: List<OrganizationEvidenceEdgeEntity>)

    @Insert
    suspend fun insertCoverage(rows: List<OrganizationEvidenceCoverageEntity>)

    @Query(
        """SELECT * FROM organization_evidence_edges
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND ended_day IS NULL
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findActiveEdgesByCampaign(campaignKey: String): List<OrganizationEvidenceEdgeEntity>

    @Query(
        """SELECT * FROM organization_evidence_edges
            WHERE campaign_key = :campaignKey AND is_reverted = 0
              AND observed_day <= :day AND (ended_day IS NULL OR ended_day > :day)
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findEdgesAt(campaignKey: String, day: Int): List<OrganizationEvidenceEdgeEntity>

    @Query(
        """SELECT * FROM organization_evidence_edges
            WHERE campaign_key = :campaignKey AND hero_id = :heroId AND is_reverted = 0
              AND observed_day <= :day AND (ended_day IS NULL OR ended_day > :day)
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findEdgesByHeroAt(campaignKey: String, heroId: String, day: Int): List<OrganizationEvidenceEdgeEntity>

    @Query(
        """SELECT * FROM organization_evidence_edges
            WHERE campaign_key = :campaignKey AND hero_id = :heroId AND is_reverted = 0
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findEdgeHistoryByHero(campaignKey: String, heroId: String): List<OrganizationEvidenceEdgeEntity>

    @Query(
        """SELECT * FROM organization_evidence_coverage WHERE id IN (
            SELECT id FROM (
                SELECT id, ROW_NUMBER() OVER (
                    PARTITION BY organization_scope, organization_id, source, slot
                    ORDER BY observed_day DESC, id DESC
                ) AS position
                FROM organization_evidence_coverage
                WHERE campaign_key = :campaignKey AND is_reverted = 0 AND observed_day <= :day
            ) WHERE position = 1
        )""",
    )
    suspend fun findLatestCoverageAt(campaignKey: String, day: Int): List<OrganizationEvidenceCoverageEntity>

    @Query(
        """SELECT * FROM organization_evidence_coverage
            WHERE campaign_key = :campaignKey AND organization_id = :organizationId AND is_reverted = 0
            ORDER BY observed_day ASC, id ASC""",
    )
    suspend fun findCoverageHistoryByOrganization(campaignKey: String, organizationId: String): List<OrganizationEvidenceCoverageEntity>

    @Query(
        """UPDATE organization_evidence_edges SET ended_day = :endedDay
            WHERE id IN (:ids) AND is_reverted = 0 AND ended_day IS NULL""",
    )
    suspend fun markEdgesEnded(ids: List<Long>, endedDay: Int)

    @Query(
        """UPDATE organization_evidence_edges SET is_reverted = 1
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND observed_day > :day""",
    )
    suspend fun markEdgesRevertedAfter(campaignKey: String, day: Int)

    @Query(
        """UPDATE organization_evidence_edges SET ended_day = NULL
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND ended_day > :day""",
    )
    suspend fun reopenEndedEdgesAfter(campaignKey: String, day: Int)

    @Query(
        """UPDATE organization_evidence_coverage SET is_reverted = 1
            WHERE campaign_key = :campaignKey AND is_reverted = 0 AND observed_day > :day""",
    )
    suspend fun markCoverageRevertedAfter(campaignKey: String, day: Int)

    @Transaction
    suspend fun snapshotAt(campaignKey: String, day: Int): OrganizationEvidenceSnapshot =
        OrganizationEvidenceSnapshot(
            edges = findEdgesAt(campaignKey, day),
            coverage = findLatestCoverageAt(campaignKey, day),
        )

    @Transaction
    suspend fun snapshotByHeroAt(campaignKey: String, heroId: String, day: Int): OrganizationEvidenceSnapshot =
        OrganizationEvidenceSnapshot(
            edges = findEdgesByHeroAt(campaignKey, heroId, day),
            coverage = findLatestCoverageAt(campaignKey, day),
        )

    suspend fun markRevertedAfter(campaignKey: String, day: Int) {
        markEdgesRevertedAfter(campaignKey, day)
        reopenEndedEdgesAfter(campaignKey, day)
        markCoverageRevertedAfter(campaignKey, day)
    }
}
