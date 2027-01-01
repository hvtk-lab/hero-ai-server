package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.server.domain.social.SocialDayTickCoordinator
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.infra.database.dao.NativeOutgoingBaselineDao
import io.github.hvtklab.heroai.server.infra.database.dao.PendingChoiceDao
import io.github.hvtklab.heroai.server.infra.database.dao.PendingCommandDao
import io.github.hvtklab.heroai.server.infra.database.dao.PlayerCrushDao
import io.github.hvtklab.heroai.server.infra.database.dao.RelationshipDao
import io.github.hvtklab.heroai.server.infra.database.dao.SocialBondDao
import io.github.hvtklab.heroai.server.infra.database.entity.CampaignEntity
import io.github.hvtklab.heroai.server.infra.database.entity.NativeOutgoingBaselineEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus
import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
import io.github.hvtklab.heroai.server.domain.social.OrganizationAffiliationResolver
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationAffiliationExplanation
import io.github.hvtklab.heroai.server.infra.database.dao.FamilyEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.HeroDirectoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.OrganizationEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.OrganizationEvidenceSnapshot
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceCoverageEntity
import kotlinx.coroutines.CancellationException

internal class WorldEvidence(
    val campaignKey: String,
    val cutoffDay: Int,
    val family: PreparedFamilyEvidence?,
    val familyCoverage: List<FamilyEvidenceCoverageEntity>,
    val familyAvailable: Boolean,
    organizationSnapshot: OrganizationEvidenceSnapshot?,
) {
    val organizations: OrganizationAffiliationExplanation? by lazy(LazyThreadSafetyMode.NONE) {
        organizationSnapshot?.let {
            OrganizationAffiliationResolver.resolve(campaignKey, cutoffDay, it.edges, it.coverage)
        }
    }
}

/** Loads evidence once per consumer cutoff. The result is owned by the caller's transaction. */
internal class WorldContextLoader(
    private val families: FamilyEvidenceDao?,
    private val organizations: OrganizationEvidenceDao?,
    private val heroes: HeroDirectoryDao? = null,
    private val relationshipDao: RelationshipDao,
    private val pendingCommandDao: PendingCommandDao? = null,
    private val pendingChoiceDao: PendingChoiceDao? = null,
    private val playerCrushDao: PlayerCrushDao? = null,
    private val socialBondDao: SocialBondDao? = null,
    private val nativeOutgoingBaselineDao: NativeOutgoingBaselineDao? = null,
) {
    suspend fun evidence(
        campaignKey: String,
        cutoffDay: Int,
        scenarioId: String?,
        scenarioProfile: NativeScenarioProfileSnapshot?,
        tolerateUnreadableFamily: Boolean = false,
    ): WorldEvidence {
        var familyAvailable = true
        val family = try {
            families?.snapshotAt(campaignKey, cutoffDay)
        } catch (failure: Exception) {
            if (!tolerateUnreadableFamily || failure is CancellationException) throw failure
            familyAvailable = false
            null
        }
        val organization = organizations?.snapshotAt(campaignKey, cutoffDay)
        val prepared = family?.let {
            PreparedFamilyEvidence.prepare(
                campaignKey = campaignKey,
                cutoffDay = cutoffDay,
                edges = it.edges,
                coverage = it.coverage,
                scenarioId = scenarioId,
                organizationEdges = organization?.edges.orEmpty(),
                organizationCoverage = organization?.coverage.orEmpty(),
                scenarioProfile = scenarioProfile,
            )
        }
        return WorldEvidence(campaignKey, cutoffDay, prepared, family?.coverage.orEmpty(), familyAvailable, organization)
    }

    suspend fun directory(campaignKey: String, cutoffDay: Int, roster: Map<String, String>): Map<String, HeroDirectoryEntry> =
        buildMap {
            for ((id, name) in roster) put(id, HeroDirectoryEntry(id, name, LookupPartnerStatus.ACTIVE))
            for (entry in heroes?.findLatestAt(campaignKey, cutoffDay).orEmpty()) {
                put(entry.heroId, HeroDirectoryEntry(entry.heroId, entry.name, entry.status))
            }
        }

    suspend fun dayTick(
        campaign: CampaignEntity,
        playerHeroId: HeroId,
        tick: SocialDayTickCoordinator.Tick,
        gameDay: Int,
        effectiveProfile: NativeScenarioProfileSnapshot?,
    ): DayTickWorldState {
        val key = campaign.campaignKey
        val loadAllBonds = tick.needsAllBonds || (tick.hasRoster && (nativeOutgoingBaselineDao != null || families != null))
        val existingRelationshipsRaw = if (loadAllBonds || tick.hasRoster) {
            relationshipDao.findActiveByCampaign(key, participant = if (loadAllBonds) null else playerHeroId.value)
                .associate { entity ->
                    val pair = HeroPair(HeroId(entity.heroAId), HeroId(entity.heroBId))
                    pair to entity.toRelationship(pair)
                }
        } else emptyMap()
        val unackedEntities = if (tick.hasRoster || loadAllBonds) {
            checkNotNull(pendingCommandDao).findUnacked(key)
        } else emptyList()
        val unackedCommands = unackedEntities.mapNotNull { decodeStoredCommand(it.payloadJson) }
        val pendingMetricPairs = unackedCommands.mapNotNullTo(hashSetOf()) {
            (it as? AdjustRelationMetricsCommand)?.pair
        }
        val pendingRepairs = unackedCommands.filterIsInstance<RevokeRelationCommand>().mapTo(hashSetOf()) { it.pair }
        val pendingBondPairs = unackedCommands.mapNotNullTo(hashSetOf()) {
            when (it) {
                is SetRelationCommand -> it.pair
                is RevokeRelationCommand -> it.pair
                else -> null
            }
        }
        val freshPendingBondPairs = unackedEntities.mapNotNullTo(hashSetOf()) { entity ->
            if (gameDay - entity.gameDay <= 1) {
                (decodeStoredCommand(entity.payloadJson) as? SetRelationCommand)?.pair
            } else {
                null
            }
        }
        val loadedActiveChoices = if (pendingChoiceDao != null) {
            pendingChoiceDao.findActiveUnresolved(key).map { ContractJson.decodeFromString<PendingChoiceContext>(it.payloadJson) }
        } else emptyList()
        val markedCrushes = if (tick.hasRoster && playerCrushDao != null) {
            playerCrushDao.findHeroIdsByCampaign(key).mapTo(hashSetOf(), ::HeroId)
        } else emptySet()
        val needsBondLifecycle = tick.hasRoster || loadAllBonds
        val existingBondRows = if (needsBondLifecycle && socialBondDao != null) {
            socialBondDao.findAllByCampaign(key)
        } else emptyList()
        val initialActiveBonds = if (existingBondRows.isEmpty()) emptyMap() else SocialBondReconciler.effectiveActiveBonds(existingBondRows)
        val existing = if (initialActiveBonds.isEmpty()) {
            existingRelationshipsRaw
        } else {
            existingRelationshipsRaw.mapValues { (pair, rel) ->
                val bond = initialActiveBonds[pair]
                if (bond == rel.bond) rel else rel.copy(bond = bond)
            }
        }
        val existingBaselines = if (tick.hasRoster && nativeOutgoingBaselineDao != null) {
            nativeOutgoingBaselineDao.findActiveByCampaign(key)
        } else emptyList()

        val family = if (families != null && (tick.needsChoices || loadedActiveChoices.isNotEmpty() || tick.hasRoster)) {
            evidence(key, gameDay, campaign.scenarioId, effectiveProfile).family
        } else null
        return DayTickWorldState(
            relationships = existing, previousBondEpisodes = existingBondRows, outgoingBaselines = existingBaselines,
            family = family, pendingMetricPairs = pendingMetricPairs, pendingBondPairs = pendingBondPairs,
            freshPendingBondPairs = freshPendingBondPairs, pendingRepairs = pendingRepairs,
            activeChoices = loadedActiveChoices, markedCrushes = markedCrushes, includesNpcPairs = loadAllBonds,
        )
    }
}

internal class DayTickWorldState(
    var relationships: Map<HeroPair, Relationship>,
    val previousBondEpisodes: List<SocialBondEntity>,
    val outgoingBaselines: List<NativeOutgoingBaselineEntity>,
    val family: PreparedFamilyEvidence?,
    val pendingMetricPairs: Set<HeroPair>,
    val pendingBondPairs: MutableSet<HeroPair>,
    val freshPendingBondPairs: Set<HeroPair>,
    val pendingRepairs: MutableSet<HeroPair>,
    var activeChoices: List<PendingChoiceContext>,
    var markedCrushes: Set<HeroId>,
    val includesNpcPairs: Boolean,
) {
    var bondEpisodes: List<SocialBondEntity> = previousBondEpisodes
    var unverifiedPairs: Set<HeroPair> = emptySet()
    var severedPairs: Set<HeroPair> = emptySet()
}
