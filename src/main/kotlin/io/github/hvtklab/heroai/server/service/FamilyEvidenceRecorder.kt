package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.model.SiblingRole
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.server.infra.database.dao.FamilyEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity

private data class OwnerSlotKey(
    val ownerId: String,
    val source: FamilyEvidenceSource,
    val slot: FamilyEvidenceSlot,
)

private data class DirectedEdgeKey(
    val targetId: String,
    val role: FamilyEdgeRole,
    val unknownCode: Int? = null,
)

/**
 * Records normalized directed family edges and per-slot coverage transitions inside the batch transaction
 * using the shared [EvidenceDiffAccumulator] (`#81`, D19/D20).
 * Progression stages and social bonds are never treated as family evidence here.
 */
internal suspend fun FamilyEvidenceDao.recordFamilyEvidence(campaignKey: String, tick: DayTickEvent) {
    val anchorOnly = tick.scenarioProfile?.anchorFamilies?.let { anchors ->
        val rosterIds = tick.heroes.mapTo(hashSetOf()) { it.heroId }
        anchors.filterKeys { it !in rosterIds }
    }.orEmpty()
    if (tick.heroes.isEmpty() && anchorOnly.isEmpty()) return
    val day = tick.date.gameDay

    val diff = EvidenceDiffAccumulator(
        activeEdges = findActiveEdgesByCampaign(campaignKey),
        latestCoverage = findLatestCoverageAt(campaignKey, day),
        edgeSlotKey = { OwnerSlotKey(it.ownerId, it.source, it.slot) },
        edgeKey = { DirectedEdgeKey(it.targetId, it.role, it.unknownCode) },
        edgeId = { it.id },
        coverageSlotKey = { OwnerSlotKey(it.ownerId, it.source, it.slot) },
        coverageStatus = { it.status },
        edgeOrder = edgeKeyOrder,
        buildEdge = { key, edge ->
            FamilyEvidenceEdgeEntity(
                campaignKey = campaignKey,
                ownerId = key.ownerId,
                targetId = edge.targetId,
                source = key.source,
                slot = key.slot,
                role = edge.role,
                unknownCode = edge.unknownCode,
                observedDay = day,
            )
        },
        buildCoverage = { key, status ->
            FamilyEvidenceCoverageEntity(
                campaignKey = campaignKey,
                ownerId = key.ownerId,
                source = key.source,
                slot = key.slot,
                status = status,
                observedDay = day,
            )
        },
    )

    fun recordSlots(ownerId: String, source: FamilyEvidenceSource, snapshot: NativeFamilySnapshot?) {
        for (slot in FamilyEvidenceSlot.entries) {
            diff.applySlot(OwnerSlotKey(ownerId, source, slot), snapshot?.extractSlot(slot))
        }
    }

    for (hero in tick.heroes) {
        val ownerId = hero.heroId.value
        val social = hero.nativeSocial
        for (source in FamilyEvidenceSource.entries) {
            val snapshot = when (source) {
                FamilyEvidenceSource.SCENARIO -> social?.scenarioFamily
                FamilyEvidenceSource.LIVE -> social?.liveFamily
                FamilyEvidenceSource.CURATED_HISTORICAL -> continue
            }
            recordSlots(ownerId, source, snapshot)
        }
    }

    // Absent/deceased loaded runtime anchors are recorded strictly under LIVE (R2).
    for ((heroId, snapshot) in anchorOnly) {
        recordSlots(heroId.value, FamilyEvidenceSource.LIVE, snapshot)
    }

    if (diff.edgeIdsToEnd.isNotEmpty()) {
        diff.edgeIdsToEnd.chunked(500).forEach { chunk -> markEdgesEnded(chunk, day) }
    }
    if (diff.edgesToInsert.isNotEmpty()) insertEdges(diff.edgesToInsert)
    if (diff.coverageToInsert.isNotEmpty()) insertCoverage(diff.coverageToInsert)
}

private val edgeKeyOrder = compareBy<DirectedEdgeKey>(
    { it.targetId },
    { it.role.name },
    { it.unknownCode ?: Int.MIN_VALUE },
)

private fun NativeFamilySnapshot.extractSlot(slot: FamilyEvidenceSlot): Set<DirectedEdgeKey>? = when (slot) {
    FamilyEvidenceSlot.FATHERS -> fathers?.mapTo(linkedSetOf()) { DirectedEdgeKey(it.value, FamilyEdgeRole.FATHER) }
    FamilyEvidenceSlot.MOTHERS -> mothers?.mapTo(linkedSetOf()) { DirectedEdgeKey(it.value, FamilyEdgeRole.MOTHER) }
    FamilyEvidenceSlot.CHILDREN -> children?.mapTo(linkedSetOf()) { DirectedEdgeKey(it.value, FamilyEdgeRole.CHILD) }
    FamilyEvidenceSlot.SIBLINGS -> siblings?.entries?.mapTo(linkedSetOf()) { (id, role) ->
        DirectedEdgeKey(
            targetId = id.value,
            role = when (role) {
                SiblingRole.BROTHER -> FamilyEdgeRole.BROTHER
                SiblingRole.SISTER -> FamilyEdgeRole.SISTER
                SiblingRole.SIBLING -> FamilyEdgeRole.SIBLING
            },
        )
    }
    FamilyEvidenceSlot.UNKNOWN_ROLE_CODES -> unknownRoleCodes?.entries?.mapTo(linkedSetOf()) { (id, code) ->
        DirectedEdgeKey(targetId = id.value, role = FamilyEdgeRole.UNKNOWN, unknownCode = code)
    }
}
