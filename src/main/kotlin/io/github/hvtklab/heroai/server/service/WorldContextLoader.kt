package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MilestoneEligibility
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceType
import io.github.hvtklab.heroai.server.domain.social.model.HeroIdentityResolver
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
import io.github.hvtklab.heroai.server.infra.database.dao.HeroDirectoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.HeroIdentityDao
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
    val identities: HeroIdentityResolver = HeroIdentityResolver.EMPTY,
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
    private val heroIdentityDao: HeroIdentityDao? = null,
) {
    suspend fun activeHeroIds(
        campaignKey: String,
        cutoffDay: Int,
        roster: Map<String, String>? = null,
        capturedRosterIds: Set<String>? = null,
    ): Set<String>? {
        if (capturedRosterIds != null && capturedRosterIds.isNotEmpty()) return capturedRosterIds
        if (roster == null && heroes == null) return null
        val raw = buildMap {
            if (roster != null) {
                for ((id, name) in roster) put(id, HeroDirectoryEntry(id, name, LookupPartnerStatus.ACTIVE))
            }
            for (entry in heroes?.findLatestAt(campaignKey, cutoffDay).orEmpty()) {
                put(entry.heroId, HeroDirectoryEntry(entry.heroId, entry.name, entry.status))
            }
        }
        return raw.values.asSequence()
            .filter { it.status == LookupPartnerStatus.ACTIVE }
            .mapTo(hashSetOf()) { it.heroId }
    }

    suspend fun identities(
        campaignKey: String,
        cutoffDay: Int,
        activeHeroIds: Set<String>?,
    ): HeroIdentityResolver {
        val dao = heroIdentityDao ?: return HeroIdentityResolver.fromEntities(emptyList(), activeHeroIds, null)
        val aliases = dao.findAliasesAt(campaignKey, cutoffDay)
        if (aliases.isEmpty()) return HeroIdentityResolver.fromEntities(emptyList(), activeHeroIds, null)
        val latestCoverage = dao.findLatestCoverageAt(campaignKey, cutoffDay)
        return HeroIdentityResolver.fromEntities(aliases, activeHeroIds, latestCoverage?.status)
    }

    suspend fun evidence(
        campaignKey: String,
        cutoffDay: Int,
        scenarioId: String?,
        scenarioProfile: NativeScenarioProfileSnapshot?,
        tolerateUnreadableFamily: Boolean = false,
        sessionEpoch: Long? = null,
        activeHeroIds: Set<String>?,
    ): WorldEvidence {
        val identities = identities(campaignKey, cutoffDay, activeHeroIds)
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
                identities = identities,
            )
        }
        return WorldEvidence(campaignKey, cutoffDay, prepared, family?.coverage.orEmpty(), familyAvailable, organization, identities)
    }

    suspend fun directory(
        campaignKey: String,
        cutoffDay: Int,
        roster: Map<String, String>,
        identities: HeroIdentityResolver = HeroIdentityResolver.EMPTY,
    ): Map<String, HeroDirectoryEntry> {
        val raw = buildMap {
            for ((id, name) in roster) put(id, HeroDirectoryEntry(id, name, LookupPartnerStatus.ACTIVE))
            for (entry in heroes?.findLatestAt(campaignKey, cutoffDay).orEmpty()) {
                put(entry.heroId, HeroDirectoryEntry(entry.heroId, entry.name, entry.status))
            }
        }
        return mergeDirectory(raw, identities)
    }

    internal fun mergeDirectory(
        raw: Map<String, HeroDirectoryEntry>,
        identities: HeroIdentityResolver,
    ): Map<String, HeroDirectoryEntry> {
        if (identities.isEmpty) return raw
        val merged = linkedMapOf<String, HeroDirectoryEntry>()
        // First pass: place non-historical (runtime / unaliased) entries so runtime name & status take precedence.
        for ((id, entry) in raw) {
            val canonical = identities.canonicalId(id)
            if (canonical == id) {
                merged[canonical] = entry
            }
        }
        // Second pass: only fill name fallback from historical records when the runtime ID is absent
        // from directory — never copy ACTIVE or DECEASED status from the historical ID (M2 F1 R3).
        for ((id, entry) in raw) {
            val canonical = identities.canonicalId(id)
            if (canonical != id && canonical !in merged) {
                merged[canonical] = HeroDirectoryEntry(
                    heroId = canonical,
                    name = entry.name,
                    status = LookupPartnerStatus.NOT_IN_PLAY,
                )
            }
        }
        return merged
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
        val rawDirectory = directory(campaignKey, cutoffDay, roster)
        val activeHeroIds = rawDirectory.values.asSequence()
            .filter { it.status == LookupPartnerStatus.ACTIVE }
            .mapTo(hashSetOf()) { it.heroId }
        val evidence = evidence(
            campaignKey, cutoffDay, scenarioId, scenarioProfile,
            tolerateUnreadableFamily = true, sessionEpoch = sessionEpoch,
            activeHeroIds = activeHeroIds,
        )
        val identities = evidence.identities
        val canonicalSelected = identities.canonicalId(selected)
        val knownIds = identities.allKnownIds(canonicalSelected.value)
        val edges = readBondEdgesForIds(campaignKey, knownIds, cutoffDay)
        val socialBonds = if (socialBondDao == null) {
            emptyList()
        } else if (knownIds.size == 1) {
            socialBondDao.findByHero(campaignKey, canonicalSelected.value)
        } else {
            knownIds.flatMap { id -> socialBondDao.findByHero(campaignKey, id) }.distinctBy { it.id }
        }
        val mergedDirectory = mergeDirectory(rawDirectory, identities)
        return SnapshotWorldContext(
            evidence = evidence,
            directory = mergedDirectory,
            relationships = relationshipDao.findActiveByHero(campaignKey, canonicalSelected.value, cutoffDay),
            socialBonds = socialBonds,
            observations = edges.orEmpty(),
            bondEvidenceAvailable = edges != null,
        )
    }

    suspend fun hasBlockingCrushBond(
        campaignKey: String,
        cutoffDay: Int,
        player: HeroId,
        target: HeroId,
        identities: HeroIdentityResolver? = null,
    ): Boolean {
        val resolvedIdentities = identities ?: identities(
            campaignKey, cutoffDay, activeHeroIds(campaignKey, cutoffDay),
        )
        val canonicalPlayer = resolvedIdentities.canonicalId(player)
        val canonicalTarget = resolvedIdentities.canonicalId(target)
        if (canonicalPlayer == canonicalTarget) return true
        val playerIds = resolvedIdentities.allKnownIds(canonicalPlayer.value)
        val targetIds = resolvedIdentities.allKnownIds(canonicalTarget.value)
        val episodes = buildList {
            for (pId in playerIds) {
                for (tId in targetIds) {
                    if (pId == tId) continue
                    val pair = HeroPair.of(HeroId(pId), HeroId(tId))
                    addAll(socialBondDao?.findByPair(campaignKey, pair.heroA.value, pair.heroB.value).orEmpty())
                }
            }
        }.distinctBy { it.id }
        val normalizedEpisodes = if (resolvedIdentities.isEmpty) episodes else episodes.map { ep ->
            val a = resolvedIdentities.canonicalId(ep.heroAId)
            val b = resolvedIdentities.canonicalId(ep.heroBId)
            if (a == ep.heroAId && b == ep.heroBId) ep else {
                val pair = HeroPair.of(HeroId(a), HeroId(b))
                ep.copy(heroAId = pair.heroA.value, heroBId = pair.heroB.value)
            }
        }
        if (canonicalTarget in SocialBondReconciler.blockingPlayerCrushPartners(canonicalPlayer, normalizedEpisodes, emptyList())) return true
        val edges = readBondEdgesForIds(campaignKey, playerIds, cutoffDay) ?: return true
        val normalizedEdges = if (resolvedIdentities.isEmpty) edges else edges.mapNotNull { edge ->
            val owner = resolvedIdentities.canonicalId(edge.ownerId)
            val tgt = resolvedIdentities.canonicalId(edge.targetId)
            if (owner == tgt) null else if (owner == edge.ownerId && tgt == edge.targetId) edge else edge.copy(ownerId = owner, targetId = tgt)
        }
        return canonicalTarget in SocialBondReconciler.blockingPlayerCrushPartners(canonicalPlayer, normalizedEpisodes, normalizedEdges)
    }

    private suspend fun readBondEdgesForIds(
        campaignKey: String,
        heroIds: Set<String>,
        cutoffDay: Int,
    ): List<BondEvidenceEdgeEntity>? = try {
        val dao = bondEvidenceDao
        if (dao == null) {
            emptyList()
        } else if (heroIds.size == 1) {
            dao.findEdgesByHeroAt(campaignKey, heroIds.single(), cutoffDay)
        } else {
            heroIds.flatMap { id -> dao.findEdgesByHeroAt(campaignKey, id, cutoffDay) }
                .distinctBy { it.id }
                .sortedWith(compareBy({ it.observedDay }, { it.id }))
        }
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
        val family = if (families == null) {
            null
        } else {
            val activeIds = activeHeroIds(key, cutoffDay)
            evidence(key, cutoffDay, campaign.scenarioId, scenarioProfile, sessionEpoch = sessionEpoch, activeHeroIds = activeIds).family
        }
        return ReplyWorldState(relationships, active, unverified, unclassified, romancePartners, pendingRepairs, family, episodes)
    }

    suspend fun dayTick(
        campaign: CampaignEntity,
        playerHeroId: HeroId,
        tick: SocialDayTickCoordinator.Tick,
        gameDay: Int,
        effectiveProfile: NativeScenarioProfileSnapshot?,
        sessionEpoch: Long?,
        capturedRosterIds: Set<String>? = null,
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
            val activeIds = activeHeroIds(key, gameDay, capturedRosterIds = capturedRosterIds)
            evidence(key, gameDay, campaign.scenarioId, effectiveProfile, sessionEpoch = sessionEpoch, activeHeroIds = activeIds).family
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
