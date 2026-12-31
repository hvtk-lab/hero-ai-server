package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationSource
import io.github.hvtklab.heroai.server.infra.database.dao.RelationshipDao
import io.github.hvtklab.heroai.server.infra.database.dao.SpecialRelationDao
import io.github.hvtklab.heroai.server.infra.database.entity.SpecialRelationEntity
import kotlinx.serialization.Serializable

/** Server-only intent persisted with the queued command. No metrics are copied across the wait. */
@Serializable
internal data class KinshipRepair(
    val role: SpecialRelationType,
    val rowIds: List<Long>,
    val replacement: SpecialRelationType?,
    val reverse: SpecialRelationType?,
    val stageA: RelationStage,
    val stageB: RelationStage,
    val expectedRole: SpecialRelationType?,
    val direct: Boolean,
) {
    /** Called inside the ingest or acknowledgment transaction. Ignore a superseding bond. */
    suspend fun finish(
        key: String,
        pair: HeroPair,
        day: Int,
        rows: SpecialRelationDao,
        relationships: RelationshipDao,
    ) {
        val a = pair.heroA.value
        val b = pair.heroB.value
        val active = (rows.findByOwner(key, a) + rows.findByOwner(key, b)).filter {
            it.endedDay == null && ((it.ownerId == a && it.partnerId == b) || (it.ownerId == b && it.partnerId == a))
        }
        if (active.filter { it.role == role }.map { it.id }.toSet() != rowIds.toSet()) return
        if (active.any { it.role == SpecialRelationType.SPOUSE }) return
        val current = relationships.findActivePair(key, a, b)
        if (current?.specialRole != expectedRole) return
        rowIds.forEach { rows.markEnded(it, SpecialRelationEndReason.REVOKED_KINSHIP, day) }
        if (direct) {
            for ((owner, partner, label) in listOf(Triple(a, b, replacement), Triple(b, a, reverse))) {
                if (label?.isBloodRelative != true || active.any { it.ownerId == owner && it.role.isBloodRelative }) continue
                rows.insert(SpecialRelationEntity(
                    campaignKey = key, ownerId = owner, partnerId = partner, role = label,
                    source = SpecialRelationSource.SIMULATION, startedDay = day,
                ))
            }
        }
        if (current != null && (expectedRole == role || expectedRole == null)) {
            relationships.upsert(current.copy(
                gameDay = maxOf(day, current.gameDay), specialRole = replacement,
                stageAToB = stageA, stageBToA = stageB,
            ))
        }
    }
}
