package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MilestoneEligibility
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceType
import io.github.hvtklab.heroai.server.domain.social.model.isRomantic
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
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.NativeOutgoingBaselineEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus
import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
import io.github.hvtklab.heroai.server.domain.social.OrganizationAffiliationResolver
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationAffiliationExplanation
import io.github.hvtklab.heroai.server.infra.database.dao.FamilyEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.BondEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.BondEvidenceSnapshot
import io.github.hvtklab.heroai.server.infra.database.dao.HeroDirectoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.OrganizationEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.OrganizationEvidenceSnapshot
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.BondEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.logging.DiagLog
import kotlinx.coroutines.CancellationException
import org.slf4j.Logger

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
    private val bondEvidenceDao: BondEvidenceDao? = null,
    private val log: Logger = DiagLog.bridge,
) {
    suspend fun evidence(
        campaignKey: String,
        cutoffDay: Int,
        scenarioId: String?,
        scenarioProfile: NativeScenarioProfileSnapshot?,
        tolerateUnreadableFamily: Boolean = false,
        sessionEpoch: Long? = null,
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
                sessionEpoch = sessionEpoch,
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

    suspend fun lookup(
        campaignKey: String,
        cutoffDay: Int,
        selected: HeroId,
        roster: Map<String, String>,
        scenarioId: String?,
        scenarioProfile: NativeScenarioProfileSnapshot?,
        sessionEpoch: Long? = null,
    ): SnapshotWorldContext {
        val edges = readBondEdges(campaignKey, cutoffDay)
        return SnapshotWorldContext(
            evidence = evidence(campaignKey, cutoffDay, scenarioId, scenarioProfile, tolerateUnreadableFamily = true, sessionEpoch = sessionEpoch),
            directory = directory(campaignKey, cutoffDay, roster),
            relationships = relationshipDao.findActiveByHero(campaignKey, selected.value, cutoffDay),
            socialBonds = socialBondDao?.findByHero(campaignKey, selected.value).orEmpty(),
            observations = edges?.let {
                BondEvidenceSnapshot(it, bondEvidenceDao?.findLatestCoverageAt(campaignKey, cutoffDay).orEmpty())
            },
            bondEvidenceAvailable = edges != null,
        )
    }

    suspend fun hasBlockingCrushBond(campaignKey: String, cutoffDay: Int, player: HeroId, target: HeroId): Boolean {
        val pair = HeroPair.of(player, target)
        val episodes = socialBondDao?.findByPair(campaignKey, pair.heroA.value, pair.heroB.value).orEmpty()
        if (target in SocialBondReconciler.blockingPlayerCrushPartners(player, episodes, emptyList())) return true
        val edges = readBondEdges(campaignKey, cutoffDay) ?: return true
        return target in SocialBondReconciler.blockingPlayerCrushPartners(player, episodes, edges)
    }

    private suspend fun readBondEdges(campaignKey: String, cutoffDay: Int): List<BondEvidenceEdgeEntity>? = try {
        bondEvidenceDao?.findEdgesAt(campaignKey, cutoffDay).orEmpty()
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        log.warn(DiagLog.line("crush_bond_evidence_read_failed", "campaignKey" to campaignKey, "cutoffDay" to cutoffDay), failure)
        null
    }

    suspend fun confirmedDeceasedAt(campaignKey: String, cutoffDay: Int): Set<HeroId> =
        heroes?.findLatestAt(campaignKey, cutoffDay).orEmpty()
            .filter { it.status == LookupPartnerStatus.DECEASED }
            .mapTo(hashSetOf()) { HeroId(it.heroId) }

    suspend fun reply(
        campaign: CampaignEntity,
        cutoffDay: Int,
        scenarioProfile: NativeScenarioProfileSnapshot?,
        sessionEpoch: Long? = null,
    ): ReplyWorldState {
        val key = campaign.campaignKey
        val episodes = socialBondDao?.findAllByCampaign(key).orEmpty()
        val active = SocialBondReconciler.effectiveActiveBonds(episodes)
        val unverified = SocialBondReconciler.unverifiedBonds(episodes).keys
        val relationships = relationshipDao.findActiveByCampaign(key).associate { row ->
            val pair = HeroPair(HeroId(row.heroAId), HeroId(row.heroBId))
            pair to row.toRelationship(pair).copy(bond = active[pair])
        }
        val observed = bondEvidenceDao?.findEdgesAt(key, cutoffDay).orEmpty()
            .filter { !it.isReverted && it.ownerId != it.targetId }
        val unclassified = observed.filter { it.bondType == BondEvidenceType.ROMANCE_UNCLASSIFIED }
            .mapTo(hashSetOf()) { HeroPair.of(HeroId(it.ownerId), HeroId(it.targetId)) }
        val romancePartners = MilestoneEligibility.indexRomancePartners(sequence {
            for ((pair, bond) in active) {
                if (bond.isRomantic) yield(pair.heroA to pair.heroB)
            }
            for (edge in observed) {
                if (edge.bondType != BondEvidenceType.SWORN_BOND) yield(HeroId(edge.ownerId) to HeroId(edge.targetId))
            }
        })
        val pendingRepairs = checkNotNull(pendingCommandDao).findUnacked(key)
            .mapNotNull { decodeStoredCommand(it.payloadJson) as? RevokeRelationCommand }
            .mapTo(hashSetOf()) { it.pair }
        val family = if (families == null) null else evidence(key, cutoffDay, campaign.scenarioId, scenarioProfile, sessionEpoch = sessionEpoch).family
        return ReplyWorldState(relationships, active, unverified, unclassified, romancePartners, pendingRepairs, family, episodes)
    }

    suspend fun dayTick(
        campaign: CampaignEntity,
        playerHeroId: HeroId,
        tick: SocialDayTickCoordinator.Tick,
        gameDay: Int,
        effectiveProfile: NativeScenarioProfileSnapshot?,
        sessionEpoch: Long?,
    ): DayTickWorldState {
        val key = campaign.campaignKey
        val loadAllBonds = tick.needsAllBonds || (tick.hasRoster && (nativeOutgoingBaselineDao != null || families != null))
        val rows = if (loadAllBonds || tick.hasRoster) {
            relationshipDao.findActiveByCampaign(key, participant = if (loadAllBonds) null else playerHeroId.value)
        } else emptyList()
        val futureRelationships = rows.filter { it.gameDay > gameDay }
            .associateBy { HeroPair(HeroId(it.heroAId), HeroId(it.heroBId)) }
        val existingRelationshipsRaw = rows.associate { row ->
            val pair = HeroPair(HeroId(row.heroAId), HeroId(row.heroBId))
            pair to row.toRelationship(pair)
        }
        val unackedCommands = if (tick.hasRoster || loadAllBonds) {
            checkNotNull(pendingCommandDao).findUnacked(key).map { decodeStoredCommand(it.payloadJson) }
        } else emptyList()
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
            nativeOutgoingBaselineDao.findByCampaign(key)
        } else emptyList()

        val family = if (families != null && (tick.needsChoices || loadedActiveChoices.isNotEmpty() || tick.hasRoster)) {
            evidence(key, gameDay, campaign.scenarioId, effectiveProfile, sessionEpoch = sessionEpoch).family
        } else null
        return DayTickWorldState(
            relationships = existing, futureRelationships = futureRelationships, previousBondEpisodes = existingBondRows, outgoingBaselines = existingBaselines,
            family = family, pendingMetricPairs = pendingMetricPairs, pendingBondPairs = pendingBondPairs,
            pendingRepairs = pendingRepairs,
            activeChoices = loadedActiveChoices, markedCrushes = markedCrushes, includesNpcPairs = loadAllBonds,
        )
    }
}

internal class DayTickWorldState(
    var relationships: Map<HeroPair, Relationship>,
    val futureRelationships: Map<HeroPair, RelationshipEntity>,
    val previousBondEpisodes: List<SocialBondEntity>,
    val outgoingBaselines: List<NativeOutgoingBaselineEntity>,
    val family: PreparedFamilyEvidence?,
    val pendingMetricPairs: Set<HeroPair>,
    val pendingBondPairs: MutableSet<HeroPair>,
    val pendingRepairs: MutableSet<HeroPair>,
    var activeChoices: List<PendingChoiceContext>,
    var markedCrushes: Set<HeroId>,
    val includesNpcPairs: Boolean,
) {
    var bondEpisodes: List<SocialBondEntity> = previousBondEpisodes
    var unverifiedPairs: Set<HeroPair> = emptySet()
    var severedPairs: Set<HeroPair> = emptySet()
}

internal data class ReplyWorldState(
    val relationships: Map<HeroPair, Relationship>,
    val activeBonds: Map<HeroPair, BondType>,
    val unverifiedPairs: Set<HeroPair>,
    val unclassifiedPairs: Set<HeroPair>,
    val romancePartners: Map<HeroId, Set<HeroId>>,
    val pendingRepairs: Set<HeroPair>,
    val family: PreparedFamilyEvidence?,
    val episodes: List<SocialBondEntity>,
)
