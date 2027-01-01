package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.id.ClanId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.observation.NativeClanSnapshot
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
 * Records normalized organization/service edges and per-slot coverage transitions inside the batch transaction
 * using the shared [EvidenceDiffAccumulator] (`#81`, D19/D20).
 */
internal suspend fun OrganizationEvidenceDao.recordOrganizationEvidence(
    campaignKey: String,
    expectedPlayerHeroId: String,
    tick: DayTickEvent,
) {
    val day = tick.date.gameDay

    val diff = EvidenceDiffAccumulator(
        activeEdges = findActiveEdgesByCampaign(campaignKey),
        latestCoverage = findLatestCoverageAt(campaignKey, day),
        edgeSlotKey = { OrgSlotKey(it.organizationScope, it.organizationId, it.source, it.slot) },
        edgeKey = { OrgHeroRoleKey(it.heroId, it.role) },
        edgeId = { it.id },
        coverageSlotKey = { OrgSlotKey(it.organizationScope, it.organizationId, it.source, it.slot) },
        coverageStatus = { it.status },
        edgeOrder = orgHeroRoleOrder,
        buildEdge = { key, edge ->
            OrganizationEvidenceEdgeEntity(
                campaignKey = campaignKey,
                organizationScope = key.scope,
                organizationId = key.organizationId,
                heroId = edge.heroId,
                source = key.source,
                slot = key.slot,
                role = edge.role,
                observedDay = day,
            )
        },
        buildCoverage = { key, status ->
            OrganizationEvidenceCoverageEntity(
                campaignKey = campaignKey,
                organizationScope = key.scope,
                organizationId = key.organizationId,
                source = key.source,
                slot = key.slot,
                status = status,
                observedDay = day,
            )
        },
    )

    fun applyClanSource(
        source: OrganizationEvidenceSource,
        clans: Map<ClanId, NativeClanSnapshot>?,
    ) {
        val knownClanIds = diff.knownSlotKeys()
            .filter { it.scope == OrganizationScope.CLAN && it.source == source }
            .map { it.organizationId }
            .toMutableSet()

        if (clans == null) {
            for (clanId in knownClanIds.sorted()) {
                diff.applySlot(OrgSlotKey(OrganizationScope.CLAN, clanId, source, OrganizationEvidenceSlot.CLAN_HEAD), null)
                diff.applySlot(OrgSlotKey(OrganizationScope.CLAN, clanId, source, OrganizationEvidenceSlot.CLAN_MEMBERS), null)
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
                diff.applySlot(headKey, emptySet())
                diff.applySlot(membersKey, emptySet())
                continue
            }
            val observedMembers = snap.memberHeroIds?.mapTo(linkedSetOf()) {
                OrgHeroRoleKey(it.value, OrganizationEdgeRole.CLAN_MEMBER)
            }
            val observedHead = when {
                snap.headHeroId != null -> setOf(OrgHeroRoleKey(snap.headHeroId!!.value, OrganizationEdgeRole.CLAN_HEAD))
                snap.memberHeroIds != null && snap.memberHeroIds!!.isEmpty() -> emptySet()
                else -> null
            }
            diff.applySlot(headKey, observedHead)
            diff.applySlot(membersKey, observedMembers)
        }
    }

    applyClanSource(OrganizationEvidenceSource.SCENARIO, tick.scenarioClans)
    applyClanSource(OrganizationEvidenceSource.LIVE, tick.liveClans)

    val household = tick.playerHousehold
    val expectedHouseholdOrgId = playerHouseholdOrgId(expectedPlayerHeroId)
    val retainersKey = OrgSlotKey(
        OrganizationScope.PLAYER_HOUSEHOLD,
        expectedHouseholdOrgId,
        OrganizationEvidenceSource.LIVE,
        OrganizationEvidenceSlot.HOUSEHOLD_RETAINERS,
    )
    val borrowedKey = OrgSlotKey(
        OrganizationScope.PLAYER_HOUSEHOLD,
        expectedHouseholdOrgId,
        OrganizationEvidenceSource.LIVE,
        OrganizationEvidenceSlot.BORROWED_RETAINERS,
    )
    if (household == null) {
        diff.applySlot(retainersKey, null)
        diff.applySlot(borrowedKey, null)
    } else if (household.principalHeroId.value != expectedPlayerHeroId) {
        organizationRecorderLogger.warn(
            "Ignoring playerHousehold with mismatched principal={} for campaign={} (expected player={}) on day={}",
            household.principalHeroId.value,
            campaignKey,
            expectedPlayerHeroId,
            day,
        )
        diff.applySlot(retainersKey, null)
        diff.applySlot(borrowedKey, null)
    } else {
        diff.applySlot(
            retainersKey,
            household.retainerHeroIds?.mapTo(linkedSetOf()) { OrgHeroRoleKey(it.value, OrganizationEdgeRole.HOUSEHOLD_RETAINER) },
        )
        diff.applySlot(
            borrowedKey,
            household.borrowedRetainerHeroIds?.mapTo(linkedSetOf()) { OrgHeroRoleKey(it.value, OrganizationEdgeRole.BORROWED_RETAINER) },
        )
    }

    if (diff.edgeIdsToEnd.isNotEmpty()) {
        diff.edgeIdsToEnd.chunked(500).forEach { chunk -> markEdgesEnded(chunk, day) }
    }
    if (diff.edgesToInsert.isNotEmpty()) insertEdges(diff.edgesToInsert)
    if (diff.coverageToInsert.isNotEmpty()) insertCoverage(diff.coverageToInsert)
}

private val orgHeroRoleOrder = compareBy<OrgHeroRoleKey>({ it.heroId }, { it.role.name })
