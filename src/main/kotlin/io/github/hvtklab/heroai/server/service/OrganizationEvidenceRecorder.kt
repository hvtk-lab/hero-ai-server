package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.observation.NativeClanSnapshot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationScope
import io.github.hvtklab.heroai.server.infra.database.dao.OrganizationEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceEdgeEntity
import org.slf4j.LoggerFactory

private val organizationRecorderLogger = LoggerFactory.getLogger("OrganizationEvidenceRecorder")

private data class OrgSlotKey(
    val scope: OrganizationScope,
    val organizationId: String,
    val source: OrganizationEvidenceSource,
    val slot: OrganizationEvidenceSlot,
)

private data class OrgHeroRoleKey(
    val heroId: String,
    val role: OrganizationEdgeRole,
)

internal fun playerHouseholdOrgId(principalHeroId: String): String = "player:$principalHeroId"

/**
 * Records normalized organization/service edges and per-slot coverage transitions inside the batch transaction.
 * A failed/unavailable read (`null`) records an `UNAVAILABLE` coverage transition without ending prior edges.
 * Only a complete read of the same (scope, organizationId, source, slot) can close omitted edges.
 */
internal suspend fun OrganizationEvidenceDao.recordOrganizationEvidence(
    campaignKey: String,
    expectedPlayerHeroId: String,
    tick: DayTickEvent,
) {
    val day = tick.date.gameDay

    val activeEdgesBySlot = findActiveEdgesByCampaign(campaignKey)
        .groupBy { OrgSlotKey(it.organizationScope, it.organizationId, it.source, it.slot) }
        .mapValues { (_, list) -> list.toMutableList() }
        .toMutableMap()

    val latestCoverageBySlot = findLatestCoverageAt(campaignKey, day)
        .associateBy { OrgSlotKey(it.organizationScope, it.organizationId, it.source, it.slot) }
        .toMutableMap()

    val edgesToInsert = mutableListOf<OrganizationEvidenceEdgeEntity>()
    val edgeIdsToEnd = mutableListOf<Long>()
    val coverageToInsert = mutableListOf<OrganizationEvidenceCoverageEntity>()

    fun applySlot(
        key: OrgSlotKey,
        observed: Set<OrgHeroRoleKey>?,
    ) {
        val newStatus = when {
            observed == null -> OrganizationCoverageStatus.UNAVAILABLE
            observed.isEmpty() -> OrganizationCoverageStatus.EMPTY
            else -> OrganizationCoverageStatus.PRESENT
        }
        val priorStatus = latestCoverageBySlot[key]?.status
        if (priorStatus == null && newStatus == OrganizationCoverageStatus.UNAVAILABLE) return

        if (priorStatus != newStatus) {
            val row = OrganizationEvidenceCoverageEntity(
                campaignKey = campaignKey,
                organizationScope = key.scope,
                organizationId = key.organizationId,
                source = key.source,
                slot = key.slot,
                status = newStatus,
                observedDay = day,
            )
            coverageToInsert += row
            latestCoverageBySlot[key] = row
        }

        if (observed == null) return

        val currentRows = activeEdgesBySlot.getOrPut(key) { mutableListOf() }
        val currentByHeroRole = currentRows.associateBy { OrgHeroRoleKey(it.heroId, it.role) }

        for ((edgeKey, existing) in currentByHeroRole) {
            if (edgeKey !in observed) {
                if (existing.id > 0) edgeIdsToEnd += existing.id
                currentRows.remove(existing)
            }
        }
        for (edgeKey in observed.sortedWith(orgHeroRoleOrder)) {
            if (edgeKey !in currentByHeroRole) {
                val row = OrganizationEvidenceEdgeEntity(
                    campaignKey = campaignKey,
                    organizationScope = key.scope,
                    organizationId = key.organizationId,
                    heroId = edgeKey.heroId,
                    source = key.source,
                    slot = key.slot,
                    role = edgeKey.role,
                    observedDay = day,
                )
                edgesToInsert += row
                currentRows += row
            }
        }
    }

    fun applyClanSource(
        source: OrganizationEvidenceSource,
        clans: Map<io.github.hvtklab.heroai.contract.common.id.ClanId, NativeClanSnapshot>?,
    ) {
        val knownClanIds = (activeEdgesBySlot.keys + latestCoverageBySlot.keys)
            .filter { it.scope == OrganizationScope.CLAN && it.source == source }
            .map { it.organizationId }
            .toMutableSet()

        if (clans == null) {
            // Whole-source read failed: mark all previously observed clans for this source UNAVAILABLE without ending edges.
            for (clanId in knownClanIds.sorted()) {
                applySlot(OrgSlotKey(OrganizationScope.CLAN, clanId, source, OrganizationEvidenceSlot.CLAN_HEAD), null)
                applySlot(OrgSlotKey(OrganizationScope.CLAN, clanId, source, OrganizationEvidenceSlot.CLAN_MEMBERS), null)
            }
            return
        }

        val observedById = clans.entries.associate { (id, snap) -> id.value to snap }
        val allClanIds = (knownClanIds + observedById.keys).sorted()
        for (clanId in allClanIds) {
            val snap = observedById[clanId]
            val headKey = OrgSlotKey(OrganizationScope.CLAN, clanId, source, OrganizationEvidenceSlot.CLAN_HEAD)
            val membersKey = OrgSlotKey(OrganizationScope.CLAN, clanId, source, OrganizationEvidenceSlot.CLAN_MEMBERS)
            if (snap == null) {
                // Complete clan map omitted this previously observed clan -> confirmed empty in this source.
                applySlot(headKey, emptySet())
                applySlot(membersKey, emptySet())
                continue
            }
            val observedMembers = snap.memberHeroIds?.mapTo(linkedSetOf()) {
                OrgHeroRoleKey(it.value, OrganizationEdgeRole.CLAN_MEMBER)
            }
            // Head is confirmed empty when memberHeroIds is confirmed empty and headHeroId is null;
            // if headHeroId is null while memberHeroIds is null (or scenario source omits head), treat head as UNAVAILABLE.
            val observedHead = when {
                snap.headHeroId != null -> setOf(OrgHeroRoleKey(snap.headHeroId!!.value, OrganizationEdgeRole.CLAN_HEAD))
                snap.memberHeroIds != null && snap.memberHeroIds!!.isEmpty() -> emptySet()
                else -> null
            }
            applySlot(headKey, observedHead)
            applySlot(membersKey, observedMembers)
        }
    }

    applyClanSource(OrganizationEvidenceSource.SCENARIO, tick.scenarioClans)
    applyClanSource(OrganizationEvidenceSource.LIVE, tick.liveClans)

    val household = tick.playerHousehold
    val expectedHouseholdOrgId = playerHouseholdOrgId(expectedPlayerHeroId)
    if (household == null) {
        applySlot(OrgSlotKey(OrganizationScope.PLAYER_HOUSEHOLD, expectedHouseholdOrgId, OrganizationEvidenceSource.LIVE, OrganizationEvidenceSlot.HOUSEHOLD_RETAINERS), null)
        applySlot(OrgSlotKey(OrganizationScope.PLAYER_HOUSEHOLD, expectedHouseholdOrgId, OrganizationEvidenceSource.LIVE, OrganizationEvidenceSlot.BORROWED_RETAINERS), null)
    } else if (household.principalHeroId.value != expectedPlayerHeroId) {
        // Never attribute service to an unexpected principal; mark expected player's household UNAVAILABLE and preserve prior edges.
        organizationRecorderLogger.warn(
            "Ignoring playerHousehold with mismatched principal={} for campaign={} (expected player={}) on day={}",
            household.principalHeroId.value,
            campaignKey,
            expectedPlayerHeroId,
            day,
        )
        applySlot(OrgSlotKey(OrganizationScope.PLAYER_HOUSEHOLD, expectedHouseholdOrgId, OrganizationEvidenceSource.LIVE, OrganizationEvidenceSlot.HOUSEHOLD_RETAINERS), null)
        applySlot(OrgSlotKey(OrganizationScope.PLAYER_HOUSEHOLD, expectedHouseholdOrgId, OrganizationEvidenceSource.LIVE, OrganizationEvidenceSlot.BORROWED_RETAINERS), null)
    } else {
        applySlot(
            OrgSlotKey(OrganizationScope.PLAYER_HOUSEHOLD, expectedHouseholdOrgId, OrganizationEvidenceSource.LIVE, OrganizationEvidenceSlot.HOUSEHOLD_RETAINERS),
            household.retainerHeroIds?.mapTo(linkedSetOf()) { OrgHeroRoleKey(it.value, OrganizationEdgeRole.HOUSEHOLD_RETAINER) },
        )
        applySlot(
            OrgSlotKey(OrganizationScope.PLAYER_HOUSEHOLD, expectedHouseholdOrgId, OrganizationEvidenceSource.LIVE, OrganizationEvidenceSlot.BORROWED_RETAINERS),
            household.borrowedRetainerHeroIds?.mapTo(linkedSetOf()) { OrgHeroRoleKey(it.value, OrganizationEdgeRole.BORROWED_RETAINER) },
        )
    }

    if (edgeIdsToEnd.isNotEmpty()) {
        edgeIdsToEnd.chunked(500).forEach { chunk -> markEdgesEnded(chunk, day) }
    }
    if (edgesToInsert.isNotEmpty()) insertEdges(edgesToInsert)
    if (coverageToInsert.isNotEmpty()) insertCoverage(coverageToInsert)
}

private val orgHeroRoleOrder = compareBy<OrgHeroRoleKey>({ it.heroId }, { it.role.name })
