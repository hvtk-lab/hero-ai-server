package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
import io.github.hvtklab.heroai.server.domain.social.SocialDayTickCoordinator
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.ProposalEligibility
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.VanillaVerificationFailure
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.MajorEventMemory
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.dao.BondEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.FamilyEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.HeroDirectoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.NativeOutgoingBaselineDao
import io.github.hvtklab.heroai.server.infra.database.dao.OrganizationEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.PendingChoiceDao
import io.github.hvtklab.heroai.server.infra.database.dao.PendingCommandDao
import io.github.hvtklab.heroai.server.infra.database.dao.PlayerCrushDao
import io.github.hvtklab.heroai.server.infra.database.dao.RelationshipDao
import io.github.hvtklab.heroai.server.infra.database.dao.SocialBondDao
import io.github.hvtklab.heroai.server.infra.database.entity.CampaignEntity
import io.github.hvtklab.heroai.server.logging.DiagLog
import org.slf4j.Logger

/** Sequences the native reconciliation stages inside the event processor's writer transaction. */
internal class ReconciliationOrchestrator(
    private val loader: WorldContextLoader,
    private val relationshipDao: RelationshipDao,
    private val pendingCommandDao: PendingCommandDao,
    private val pendingChoiceDao: PendingChoiceDao?,
    private val playerCrushDao: PlayerCrushDao?,
    private val bondEvidenceDao: BondEvidenceDao?,
    private val socialBondDao: SocialBondDao?,
    private val nativeOutgoingBaselineDao: NativeOutgoingBaselineDao?,
    private val familyEvidenceDao: FamilyEvidenceDao?,
    private val organizationEvidenceDao: OrganizationEvidenceDao?,
    private val heroDirectoryDao: HeroDirectoryDao?,
    private val nextCommandId: () -> CommandId,
    private val recordNativeMemory: suspend (String, HeroId, Int, MajorEventMemory) -> Unit,
    private val enqueueRepairs: suspend (String, Int, List<ServerCommand>, Map<HeroPair, KinshipRepair>) -> Int,
    private val nanoTime: () -> Long,
    private val log: Logger,
) {
    data class Result(
        val state: DayTickWorldState,
        val queuedCommands: Int,
        val afterLoadNs: Long,
        val loadedRelationshipCount: Int,
    )

    suspend fun reconcile(
        campaign: CampaignEntity,
        playerHeroId: HeroId,
        tick: SocialDayTickCoordinator.Tick,
        rawEvent: DayTickEvent,
        effectiveProfile: NativeScenarioProfileSnapshot?,
        audits: MutableList<String>,
    ): Result {
        val stageTimes = if (log.isDebugEnabled) linkedMapOf<String, Long>() else null
        var stageStart = if (stageTimes != null) System.nanoTime() else 0L
        fun markStage(stage: String) {
            if (stageTimes != null) {
                val now = System.nanoTime()
                stageTimes[stage] = (now - stageStart) / 1_000_000
                stageStart = now
            }
        }
        val key = campaign.campaignKey
        val gameDay = rawEvent.date.gameDay
        familyEvidenceDao?.recordFamilyEvidence(key, rawEvent)
        organizationEvidenceDao?.recordOrganizationEvidence(key, playerHeroId.value, rawEvent)
        bondEvidenceDao?.recordBondEvidence(key, rawEvent)
        heroDirectoryDao?.let { HeroDirectoryRecorder.record(it, key, rawEvent) }

        markStage("recordObservations")
        val state = loader.dayTick(campaign, playerHeroId, tick, gameDay, effectiveProfile)
        val afterLoadNs = nanoTime()
        val loadedRelationshipCount = state.relationships.size
        markStage("loadWorld")
        val verificationFailure = state.family?.verification?.failure
        if (effectiveProfile != null && verificationFailure != null &&
            verificationFailure != VanillaVerificationFailure.UNSUPPORTED_SCENARIO &&
            verificationFailure != VanillaVerificationFailure.NO_CURATED_PACKS
        ) {
            log.warn(DiagLog.line(
                "scenario_proof_rejected",
                "campaignKey" to key, "gameDay" to gameDay, "reason" to verificationFailure.name,
            ))
        }
        if (state.includesNpcPairs || tick.hasRoster) {
            NativeSocialDiagnostics.compare(rawEvent, playerHeroId, state.relationships, state.includesNpcPairs, log)
        }
        markStage("nativeDiagnostics")

        val stages = TickStages(key, gameDay, playerHeroId, tick, rawEvent, state, audits)
        stages.reconcileBonds()
        markStage("reconcileBonds")
        stages.reconcileNativeOutgoing()
        markStage("reconcileNativeOutgoing")
        stages.reconcileCrush()
        markStage("reconcileCrush")
        stages.seedHistory()
        markStage("seedHistory")
        val queuedCommands = stages.repairKinship()
        markStage("repairKinship")
        stages.applyFriendshipCap()
        markStage("applyFriendshipCap")
        stages.withdrawChoices()
        markStage("withdrawChoices")
        if (stageTimes != null) {
            log.debug(DiagLog.line(
                "reconciliation_stages",
                "campaignKey" to key, "gameDay" to gameDay,
                "stageMs" to stageTimes.entries.joinToString(",") { "${it.key}:${it.value}" },
                "graphPreparations" to (state.family?.graphPreparationCount ?: 0),
                "pairVerdicts" to (state.family?.resolvedPairCount ?: 0),
            ))
        }
        return Result(state, queuedCommands, afterLoadNs, loadedRelationshipCount)
    }

    private inner class TickStages(
        val key: String,
        val gameDay: Int,
        val playerHeroId: HeroId,
        val tick: SocialDayTickCoordinator.Tick,
        val rawEvent: DayTickEvent,
        val state: DayTickWorldState,
        val audits: MutableList<String>,
    ) {
        private val familyEvidence = state.family
        private var endedSwornPairs: Set<HeroPair> = emptySet()
        private val protectedKinshipPairs: Set<HeroPair> by lazy(LazyThreadSafetyMode.NONE) {
            if (familyEvidence == null) emptySet() else state.previousBondEpisodes.asSequence()
            .filter {
                !it.isReverted &&
                    it.status == SocialBondStatus.ACTIVE &&
                    it.bondType != BondType.SPOUSE &&
                    it.heroAId != playerHeroId.value &&
                    it.heroBId != playerHeroId.value
            }
            .map { HeroPair.of(HeroId(it.heroAId), HeroId(it.heroBId)) }
            .distinct()
            .filter { familyEvidence.hasConfirmedKinship(it.heroA.value, it.heroB.value) }
            .toSet()
        }

        suspend fun reconcileBonds() {
            val bondDiff = if (tick.hasRoster && socialBondDao != null) {
                SocialBondReconciler.reconcile(
                    campaignKey = key,
                    playerHeroId = playerHeroId,
                    gameDay = gameDay,
                    heroes = rawEvent.heroes,
                    existingEpisodes = state.previousBondEpisodes,
                    pendingBondPairs = state.pendingBondPairs,
                    deceasedHeroIds = rawEvent.deceasedHeroIds,
                    protectedKinshipPairs = protectedKinshipPairs,
                ).also { diff ->
                    socialBondDao.applyReconciliation(diff)
                    audits.addAll(diff.conflictLogs)
                    for (memory in diff.memories) recordNativeMemory(key, playerHeroId, gameDay, memory)
                }
            } else {
                SocialBondSyncDiff()
            }
            // Reload after applySocialBondDiff so newly inserted rows carry positive SQLite ids.
            // F6: Keep bond rows loaded on empty-roster monthly decay ticks so protected bonds never decay.
            state.bondEpisodes = if ((tick.hasRoster || state.includesNpcPairs) && socialBondDao != null) {
                if (bondDiff.isEmpty) state.previousBondEpisodes else socialBondDao.findAllByCampaign(key)
            } else {
                emptyList()
            }
            val activeBondsNow = SocialBondReconciler.effectiveActiveBonds(state.bondEpisodes)
            state.unverifiedPairs = SocialBondReconciler.unverifiedBonds(state.bondEpisodes).keys
            state.relationships = if (activeBondsNow.isEmpty() && state.relationships.values.none { it.bond != null }) {
                state.relationships
            } else {
                state.relationships.mapValues { (pair, rel) ->
                    val bond = activeBondsNow[pair]
                    if (bond == rel.bond) rel else rel.copy(bond = bond)
                }
            }
            state.severedPairs = if (tick.hasRoster && socialBondDao != null) {
                SocialBondReconciler.severedPairs(state.previousBondEpisodes, bondDiff)
            } else {
                emptySet()
            }
            if (bondDiff.endings.isNotEmpty()) {
                val divorcedIds = bondDiff.endings.filter { it.endReason == SocialBondEndReason.DIVORCED }
                    .mapTo(hashSetOf()) { it.id }
                endedSwornPairs = state.previousBondEpisodes.asSequence()
                    .filter { it.bondType == BondType.SWORN_BOND && it.id in divorcedIds }
                    .map { HeroPair.of(HeroId(it.heroAId), HeroId(it.heroBId)) }
                    .filter { it in state.severedPairs }
                    .toSet()
            }
        }

        suspend fun reconcileNativeOutgoing() {
            state.relationships = if (tick.hasRoster && nativeOutgoingBaselineDao != null) {
                val outgoingDiff = NativeOutgoingReconciler.reconcile(
                    campaignKey = key,
                    playerHeroId = playerHeroId,
                    gameDay = gameDay,
                    heroes = rawEvent.heroes,
                    deceasedHeroIds = rawEvent.deceasedHeroIds,
                    existingRelationships = state.relationships,
                    existingBaselines = state.outgoingBaselines,
                    protectedBondPairs = state.pendingBondPairs + protectedKinshipPairs,
                    endedSwornPairs = endedSwornPairs,
                    severedSwornPairs = state.bondEpisodes.asSequence()
                        .filter { !it.isReverted && it.bondType == BondType.SWORN_BOND && it.endReason == SocialBondEndReason.DIVORCED }
                        .map { HeroPair.of(HeroId(it.heroAId), HeroId(it.heroBId)) }
                        .filter { it in state.severedPairs }
                        .toSet(),
                )
                if (outgoingDiff.updatedRelationships.isNotEmpty()) {
                    relationshipDao.upsertAll(outgoingDiff.updatedRelationships.map { it.toEntity(key, gameDay) })
                }
                if (outgoingDiff.updatedBaselines.isNotEmpty()) {
                    nativeOutgoingBaselineDao.upsertAll(outgoingDiff.updatedBaselines)
                }
                for (baseline in outgoingDiff.invalidatedBaselines) {
                    nativeOutgoingBaselineDao.invalidate(key, baseline.ownerId, baseline.partnerId)
                }
                for (memory in outgoingDiff.memories) recordNativeMemory(key, playerHeroId, gameDay, memory)
                outgoingDiff.summaryLine(gameDay)?.let { audits.add(it) }
                if (outgoingDiff.updatedRelationships.isEmpty()) {
                    state.relationships
                } else {
                    state.relationships + outgoingDiff.updatedRelationships.associateBy { it.pair }
                }
            } else {
                state.relationships
            }
        }

        suspend fun reconcileCrush() {
            // Reconcile player crush marks using unified ACTIVE/UNVERIFIED/ROMANCE_UNCLASSIFIED helper (R1b) + ProposalEligibility kinship.
            state.markedCrushes = if (tick.hasRoster && playerCrushDao != null && state.markedCrushes.isNotEmpty()) {
                val activeBondEdgesNow = bondEvidenceDao?.findEdgesAt(key, gameDay).orEmpty()
                val playerBondPartners = SocialBondReconciler.blockingPlayerCrushPartners(
                    playerHeroId = playerHeroId,
                    episodes = state.bondEpisodes,
                    bondEdges = activeBondEdgesNow,
                )
                val blocked = mutableListOf<HeroId>()
                val allowed = linkedSetOf<HeroId>()
                for (crushId in state.markedCrushes) {
                    val verdict = PlayerCrushPolicy.evaluate(
                        playerHeroId = playerHeroId,
                        targetHeroId = crushId,
                        hasBlockingSpecialRole = crushId in playerBondPartners,
                        preparedFamily = familyEvidence,
                        familyEvidenceAvailable = true,
                    )
                    when (verdict) {
                        PlayerCrushEligibility.ALLOWED -> allowed += crushId
                        PlayerCrushEligibility.BLOCKED -> blocked += crushId
                        PlayerCrushEligibility.DEFERRED -> Unit
                    }
                }
                if (blocked.isNotEmpty()) {
                    val sortedBlocked = blocked.sortedBy { it.value }
                    for (crushId in sortedBlocked) {
                        playerCrushDao.delete(key, crushId.value)
                    }
                    audits.add(
                        DiagLog.line(
                            "player_crush_reconcile",
                            "gameDay" to gameDay,
                            "clearedCount" to sortedBlocked.size,
                            "clearedHeroIds" to sortedBlocked.joinToString(",") { it.value },
                        ),
                    )
                }
                allowed
            } else {
                state.markedCrushes
            }
        }

        suspend fun seedHistory() {
            // Run historical seeding before KinshipBondReconciler so seeding cannot reintroduce a repaired bond.
            val seededRelationships = if (tick.hasRoster) tick.seedIfNeeded(state.relationships) else emptyList()
            state.relationships = if (seededRelationships.isEmpty()) {
                state.relationships
            } else {
                relationshipDao.upsertAll(seededRelationships.map { it.toEntity(key, gameDay) })
                state.relationships + seededRelationships.associateBy { it.pair }
            }
        }

        suspend fun repairKinship(): Int {
            // Reconcile legacy NPC-to-NPC bonds against confirmed #66 / verified curated kinship.
            return if (tick.hasRoster && familyEvidence != null && socialBondDao != null) {
                val activeRowsNow = state.bondEpisodes.filter { !it.isReverted && it.status == SocialBondStatus.ACTIVE }
                val kinshipDiff = KinshipBondReconciler.reconcile(
                    playerHeroId = playerHeroId,
                    gameDay = gameDay,
                    heroes = rawEvent.heroes,
                    relationships = state.relationships,
                    activeBondEpisodes = activeRowsNow,
                    familyEvidence = familyEvidence,
                    pendingBondPairs = state.pendingBondPairs,
                    nextCommandId = nextCommandId,
                )
                val native = kinshipDiff.commands
                val nativePairs = native.mapTo(hashSetOf()) { it.pair }
                val refused = if (native.isEmpty()) emptySet() else pendingCommandDao.refusedRepairs(key)
                    .mapNotNull { row ->
                        val cmd = decodeStoredCommand(row.payloadJson) as? RevokeRelationCommand ?: return@mapNotNull null
                        val prior = storedRepair(row.payloadJson) ?: return@mapNotNull null
                        val next = kinshipDiff.repairs[cmd.pair]
                        cmd.pair.takeIf { next?.bond == prior.bond && next.episodeIds == prior.episodeIds }
                    }.toSet()
                val episodesByPair = activeRowsNow.groupBy { HeroPair(HeroId(it.heroAId), HeroId(it.heroBId)) }
                val finishedPairs = hashSetOf<HeroPair>()
                val finishedEpisodes = hashSetOf<Long>()
                for ((pair, repair) in kinshipDiff.repairs) {
                    if (pair in nativePairs) continue
                    val current = state.futureRelationships[pair] ?: state.relationships[pair]?.toEntity(key, gameDay)
                    if (repair.finishFromSnapshot(gameDay, episodesByPair[pair].orEmpty(), current, socialBondDao, relationshipDao)) {
                        finishedPairs += pair
                        finishedEpisodes += repair.episodeIds
                        audits += DiagLog.line(
                            "kinship_repair_committed", "gameDay" to gameDay,
                            "pair" to "${pair.heroA.value}:${pair.heroB.value}",
                            "bond" to repair.bond.name, "reason" to "confirmed_kinship",
                        )
                    }
                }
                if (finishedEpisodes.isNotEmpty()) {
                    state.bondEpisodes = state.bondEpisodes.map {
                        if (it.id in finishedEpisodes) it.copy(
                            status = SocialBondStatus.ENDED, endedDay = gameDay, endReason = SocialBondEndReason.REVOKED_KINSHIP,
                        ) else it
                    }
                }
                val local = kinshipDiff.updatedRelationships.filter { it.pair in finishedPairs }
                val captureId = rawEvent.repairSnapshotId
                val authorized = if (captureId.isNullOrBlank()) emptyList() else native
                    .filterNot { it.pair in refused }
                    .map { it.copy(repairSnapshotId = captureId) }
                val queued = enqueueRepairs(key, gameDay, authorized, kinshipDiff.repairs)
                state.pendingRepairs.addAll(authorized.map { it.pair })
                state.pendingBondPairs.addAll(state.pendingRepairs)
                if (log.isDebugEnabled) kinshipDiff.auditLines.forEach { log.debug(it) }
                for (command in authorized) {
                    audits += DiagLog.line(
                        "kinship_repair_queued", "gameDay" to gameDay, "commandId" to command.commandId.value,
                        "pair" to "${command.pair.heroA.value}:${command.pair.heroB.value}",
                        "bond" to command.relation.name, "reason" to "confirmed_kinship",
                    )
                }
                state.relationships = state.relationships + local.associateBy { it.pair }
                queued
            } else {
                0
            }
        }

        fun applyFriendshipCap() {
            state.relationships = state.relationships.mapValues { (pair, rel) ->
                if (rel.bond == null && rel.maxPoints >= FriendshipStages.DEEP_BOND_THRESHOLD &&
                    familyEvidence?.hasConfirmedKinship(pair.heroA.value, pair.heroB.value) == true
                ) {
                    rel.copy(aToB = rel.aToB.copy(capAtBestFriend = true), bToA = rel.bToA.copy(capAtBestFriend = true))
                } else rel
            }
        }

        suspend fun withdrawChoices() {
            // Withdraw any open proposal or love-rival offer affected by current evidence, even between monthly runs.
            state.activeChoices = if (state.activeChoices.isNotEmpty() && pendingChoiceDao != null) {
                val remaining = mutableListOf<PendingChoiceContext>()
                for (choice in state.activeChoices) {
                    val (a, b, action) = when (choice) {
                        is PendingChoiceContext.Proposal -> Triple(playerHeroId, choice.npcId, choice.kind)
                        is PendingChoiceContext.LoveRival -> Triple(
                            choice.suitorId,
                            choice.crushId,
                            if (choice.isMarriage) ProposalKind.MARRY else ProposalKind.CONFESS,
                        )
                    }
                    val check = ProposalEligibility.checkByIds(a, b, action, directBloodRelative = false, familyEvidence = familyEvidence)
                    if (!check.isAllowed) {
                        pendingChoiceDao.markResolved(key, choice.commandId.value, gameDay)
                        pendingCommandDao.markAcked(key, listOf(choice.commandId.value), gameDay)
                        audits.add(
                            DiagLog.line(
                                "proposal_withdrawn",
                                "route" to "day_tick",
                                "commandId" to choice.commandId.value,
                                "pair" to listOf(a.value, b.value).sorted().joinToString(":"),
                                "kind" to action.name,
                                "decision" to check.decision.name,
                                "reason" to check.reason,
                                "sources" to check.sources.joinToString(",") { it.name },
                                "gameDay" to gameDay,
                            ),
                        )
                    } else {
                        remaining += choice
                    }
                }
                remaining
            } else {
                state.activeChoices
            }
        }
    }
}
