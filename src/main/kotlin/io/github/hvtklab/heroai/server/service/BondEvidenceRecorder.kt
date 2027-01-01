package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceType
import io.github.hvtklab.heroai.server.domain.social.model.toEvidenceType
import io.github.hvtklab.heroai.server.infra.database.dao.BondEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.entity.BondEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.BondEvidenceEdgeEntity

private data class BondSlotKey(
    val ownerId: String,
    val source: BondEvidenceSource,
    val slot: BondEvidenceSlot,
)

private data class DirectedBondKey(
    val targetId: String,
    val bondType: BondEvidenceType,
)

/**
 * Records normalized directed `LIVE` bond observations (`owner_id -> target_id`) and per-slot
 * availability transitions using the shared [EvidenceDiffAccumulator] (`#81`, D15/D17/D19/D20).
 *
 * Simulation bonds and legacy migration labels are never written here.
 */
internal suspend fun BondEvidenceDao.recordBondEvidence(campaignKey: String, tick: DayTickEvent) {
    if (tick.heroes.isEmpty()) return
    val day = tick.date.gameDay

    val diff = EvidenceDiffAccumulator(
        activeEdges = findActiveEdgesByCampaign(campaignKey),
        latestCoverage = findLatestCoverageAt(campaignKey, day),
        edgeSlotKey = { BondSlotKey(it.ownerId, it.source, it.slot) },
        edgeKey = { DirectedBondKey(it.targetId, it.bondType) },
        edgeId = { it.id },
        coverageSlotKey = { BondSlotKey(it.ownerId, it.source, it.slot) },
        coverageStatus = { it.status },
        edgeOrder = directedBondOrder,
        buildEdge = { key, edge ->
            BondEvidenceEdgeEntity(
                campaignKey = campaignKey,
                ownerId = key.ownerId,
                targetId = edge.targetId,
                source = key.source,
                slot = key.slot,
                bondType = edge.bondType,
                observedDay = day,
            )
        },
        buildCoverage = { key, status ->
            BondEvidenceCoverageEntity(
                campaignKey = campaignKey,
                ownerId = key.ownerId,
                source = key.source,
                slot = key.slot,
                status = status,
                observedDay = day,
            )
        },
    )

    for (hero in tick.heroes) {
        val ownerId = hero.heroId.value
        val bonds = hero.nativeSocial?.bonds
        for (slot in BondEvidenceSlot.entries) {
            diff.applySlot(
                BondSlotKey(ownerId, BondEvidenceSource.LIVE, slot),
                bonds?.extractSlot(ownerId, slot),
            )
        }
    }

    if (diff.edgeIdsToEnd.isNotEmpty()) {
        diff.edgeIdsToEnd.chunked(500).forEach { chunk -> markEdgesEnded(chunk, day) }
    }
    if (diff.edgesToInsert.isNotEmpty()) insertEdges(diff.edgesToInsert)
    if (diff.coverageToInsert.isNotEmpty()) insertCoverage(diff.coverageToInsert)
}

private val directedBondOrder = compareBy<DirectedBondKey>({ it.targetId }, { it.bondType.name })

private fun NativeBondSnapshot.extractSlot(ownerId: String, slot: BondEvidenceSlot): Set<DirectedBondKey>? = when (slot) {
    BondEvidenceSlot.SWORN -> sworn?.asSequence()
        ?.filter { it.value != ownerId }
        ?.mapTo(linkedSetOf()) { DirectedBondKey(it.value, BondEvidenceType.SWORN_BOND) }
    BondEvidenceSlot.ROMANCE -> {
        val classified = romance
        val unclassified = unclassifiedRomance
        if (classified == null && unclassified.isNullOrEmpty()) {
            null
        } else {
            linkedSetOf<DirectedBondKey>().apply {
                classified?.forEach { (id, type) ->
                    if (id.value == ownerId) return@forEach
                    require(type == BondType.BELOVED || type == BondType.LOVER) {
                        "ROMANCE slot cannot carry $type"
                    }
                    add(DirectedBondKey(id.value, type.toEvidenceType()))
                }
                unclassified?.forEach { id ->
                    if (id.value != ownerId) {
                        add(DirectedBondKey(id.value, BondEvidenceType.ROMANCE_UNCLASSIFIED))
                    }
                }
            }
        }
    }
    BondEvidenceSlot.SPOUSE -> spouse?.asSequence()
        ?.filter { it.value != ownerId }
        ?.mapTo(linkedSetOf()) { DirectedBondKey(it.value, BondEvidenceType.SPOUSE) }
}
