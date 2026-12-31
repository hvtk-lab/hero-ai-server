package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.model.SiblingRole
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.server.domain.social.model.FamilyCoverageStatus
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
 * Records normalized directed family edges and per-slot coverage transitions inside the batch transaction.
 * Compatibility `specialRelations` and player progression stages are never treated as family evidence here.
 * A failed/unavailable read (`null`) records an `UNAVAILABLE` coverage transition without ending prior edges.
 */
internal suspend fun FamilyEvidenceDao.recordFamilyEvidence(campaignKey: String, tick: DayTickEvent) {
    val anchorOnly = tick.scenarioProfile?.anchorFamilies?.let { anchors ->
        val rosterIds = tick.heroes.mapTo(hashSetOf()) { it.heroId }
        anchors.filterKeys { it !in rosterIds }
    }.orEmpty()
    if (tick.heroes.isEmpty() && anchorOnly.isEmpty()) return
    val day = tick.date.gameDay

    val activeEdgesBySlot = findActiveEdgesByCampaign(campaignKey)
        .groupBy { OwnerSlotKey(it.ownerId, it.source, it.slot) }
        .mapValues { (_, list) -> list.toMutableList() }
        .toMutableMap()

    val latestCoverageBySlot = findLatestCoverageAt(campaignKey, day)
        .associateBy { OwnerSlotKey(it.ownerId, it.source, it.slot) }
        .toMutableMap()

    val edgesToInsert = mutableListOf<FamilyEvidenceEdgeEntity>()
    val edgeIdsToEnd = mutableListOf<Long>()
    val coverageToInsert = mutableListOf<FamilyEvidenceCoverageEntity>()

    suspend fun recordSlots(ownerId: String, source: FamilyEvidenceSource, snapshot: NativeFamilySnapshot?) {
        for (slot in FamilyEvidenceSlot.entries) {
            val key = OwnerSlotKey(ownerId, source, slot)
            val observed = snapshot?.extractSlot(slot)
            val newStatus = when {
                observed == null -> FamilyCoverageStatus.UNAVAILABLE
                observed.isEmpty() -> FamilyCoverageStatus.EMPTY
                else -> FamilyCoverageStatus.PRESENT
            }

            val priorStatus = latestCoverageBySlot[key]?.status
            // Legacy or never-observed slots remain silent until a real observation arrives.
            if (priorStatus == null && newStatus == FamilyCoverageStatus.UNAVAILABLE) continue

            if (priorStatus != newStatus) {
                val row = FamilyEvidenceCoverageEntity(
                    campaignKey = campaignKey,
                    ownerId = ownerId,
                    source = source,
                    slot = slot,
                    status = newStatus,
                    observedDay = day,
                )
                coverageToInsert += row
                latestCoverageBySlot[key] = row
            }

            // Only a complete read (`observed != null`) can add or close edges for this (owner, source, slot).
            if (observed == null) continue

            val currentRows = activeEdgesBySlot.getOrPut(key) { mutableListOf() }
            val currentByEdge = currentRows.associateBy { DirectedEdgeKey(it.targetId, it.role, it.unknownCode) }

            for ((edgeKey, existing) in currentByEdge) {
                if (edgeKey !in observed) {
                    if (existing.id > 0) edgeIdsToEnd += existing.id
                    currentRows.remove(existing)
                }
            }

            for (edgeKey in observed.sortedWith(edgeKeyOrder)) {
                if (edgeKey !in currentByEdge) {
                    val row = FamilyEvidenceEdgeEntity(
                        campaignKey = campaignKey,
                        ownerId = ownerId,
                        targetId = edgeKey.targetId,
                        source = source,
                        slot = slot,
                        role = edgeKey.role,
                        unknownCode = edgeKey.unknownCode,
                        observedDay = day,
                    )
                    edgesToInsert += row
                    currentRows += row
                }
            }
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

    // Record absent/deceased loaded runtime anchors strictly under LIVE (R2) — never masquerading
    // as static SCENARIO catalogue evidence before verification and never altering the playable roster.
    for ((heroId, snapshot) in anchorOnly) {
        recordSlots(heroId.value, FamilyEvidenceSource.LIVE, snapshot)
    }

    if (edgeIdsToEnd.isNotEmpty()) {
        edgeIdsToEnd.chunked(500).forEach { chunk -> markEdgesEnded(chunk, day) }
    }
    if (edgesToInsert.isNotEmpty()) insertEdges(edgesToInsert)
    if (coverageToInsert.isNotEmpty()) insertCoverage(coverageToInsert)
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
