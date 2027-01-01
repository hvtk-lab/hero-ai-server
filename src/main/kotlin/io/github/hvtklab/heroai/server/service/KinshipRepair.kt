package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.dao.RelationshipDao
import io.github.hvtklab.heroai.server.infra.database.dao.SocialBondDao
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import kotlinx.serialization.Serializable

/**
 * Server-only repair intent persisted with the queued [RevokeRelationCommand] (`#81`, B11/P05/P06).
 * Matches exact current active `social_bonds` episode ID(s) so stale ACKs never mutate a newer episode.
 */
@Serializable
internal data class KinshipRepair(
    val bond: BondType,
    val episodeIds: List<Long>,
    val expectedBond: BondType? = null,
    val stageA: RelationStage,
    val stageB: RelationStage,
    val direct: Boolean,
) {
    /** Called inside the ingest or acknowledgment transaction. Ignores any superseded episode. */
    suspend fun finish(
        key: String,
        pair: HeroPair,
        day: Int,
        bonds: SocialBondDao,
        relationships: RelationshipDao,
    ): Boolean {
        val a = pair.heroA.value
        val b = pair.heroB.value
        val episodes = bonds.findByPair(key, a, b)
        if (!matches(episodes)) return false
        return finishFromSnapshot(day, episodes, relationships.findActivePair(key, a, b), bonds, relationships)
    }

    private fun matches(episodes: List<SocialBondEntity>): Boolean {
        val active = episodes.filter {
            !it.isReverted && it.status == SocialBondStatus.ACTIVE
        }
        if (active.any { it.bondType == BondType.SPOUSE }) return false
        val matchingActiveIds = active.filter { it.bondType == bond }.map { it.id }.toSet()
        return matchingActiveIds == episodeIds.toSet()
    }

    suspend fun finishFromSnapshot(
        day: Int,
        episodes: List<SocialBondEntity>,
        current: RelationshipEntity?,
        bonds: SocialBondDao,
        relationships: RelationshipDao,
    ): Boolean {
        if (!matches(episodes)) return false
        episodeIds.forEach { bonds.markEnded(it, SocialBondEndReason.REVOKED_KINSHIP, day) }
        if (current != null && (expectedBond == null || expectedBond == bond)) {
            relationships.upsert(
                current.copy(
                    gameDay = maxOf(day, current.gameDay),
                    stageAToB = stageA,
                    stageBToA = stageB,
                ),
            )
        }
        return true
    }
}
