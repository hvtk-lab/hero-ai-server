package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.ProposalFamilyCheck
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.VanillaVerificationFailure
import io.github.hvtklab.heroai.server.domain.social.model.HeroIdentityResolver
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.logging.DiagLog
import org.slf4j.Logger

/**
 * Per-DayTick diagnostics and audit formatter for native reconciliation stages (`#68`, D1–D4).
 *
 * Holds no mutable state across ticks, performs no DB/DAO calls, and routes:
 * - DEBUG/WARN lines directly to [log] (skipping clock reads and DEBUG formatting when DEBUG is disabled).
 * - Post-commit INFO audit lines into [appendAudit] so [GameEventProcessor] publishes them only on commit.
 */
internal class ReconciliationDiagnostics(
    private val campaignKey: String,
    private val gameDay: Int,
    private val log: Logger,
    private val appendAudit: (String) -> Unit,
    private val stageClock: () -> Long = System::nanoTime,
    private val formatPlannedRepair: (Int, PlannedKinshipRepair) -> String = ::defaultFormatPlannedRepair,
) {
    private val stageTimes: LinkedHashMap<String, Long>? = if (log.isDebugEnabled) linkedMapOf() else null
    private var stageStartNs: Long = if (stageTimes != null) stageClock() else 0L

    fun markStage(stage: String) {
        if (stageTimes != null) {
            val now = stageClock()
            stageTimes[stage] = (now - stageStartNs) / 1_000_000
            stageStartNs = now
        }
    }

    fun onStagesComplete(pairVerdicts: Int) {
        if (stageTimes != null) {
            log.debug(
                DiagLog.line(
                    "reconciliation_stages",
                    "campaignKey" to campaignKey,
                    "gameDay" to gameDay,
                    "stageMs" to stageTimes.entries.joinToString(",") { "${it.key}:${it.value}" },
                    "pairVerdicts" to pairVerdicts,
                ),
            )
        }
    }

    fun onScenarioProofRejected(failure: VanillaVerificationFailure?) {
        if (failure != null &&
            failure != VanillaVerificationFailure.UNSUPPORTED_SCENARIO &&
            failure != VanillaVerificationFailure.NO_CURATED_PACKS
        ) {
            log.warn(
                DiagLog.line(
                    "scenario_proof_rejected",
                    "campaignKey" to campaignKey,
                    "gameDay" to gameDay,
                    "reason" to failure.name,
                ),
            )
        }
    }

    fun onHeroIdentities(identities: HeroIdentityResolver) {
        if (!log.isDebugEnabled) return
        if (identities.receivedCount == 0) return
        val reasons = identities.quarantined.map { it.reason.name }.distinct().sorted().joinToString(",")
        log.debug(
            DiagLog.line(
                "hero_identity_resolution",
                "campaignKey" to campaignKey,
                "gameDay" to gameDay,
                "received" to identities.receivedCount,
                "applied" to identities.appliedCount,
                "quarantined" to identities.quarantined.size,
                "reasons" to reasons.ifEmpty { null },
            ),
        )
    }

    fun onHeroLifecycleSuppression(record: HeroDirectoryRecordResult) {
        if (!record.hasLifecycleSuppressionChange) return
        appendAudit(
            DiagLog.line(
                "hero_pre_birth_death_reconcile",
                "gameDay" to gameDay,
                "newlySuppressed" to record.newlySuppressedCount,
                "retainedSuppressed" to record.retainedSuppressedCount,
                "confirmedActive" to record.confirmedActiveFromSuppressedCount,
                "healedStaleDeceased" to record.healedStaleDeceasedCount,
                "coverage" to if (record.preBirthCoverageAvailable) "present" else "unavailable",
            ),
        )
    }

    fun onBondConflicts(conflicts: List<BondClaimConflict>) {
        for (conflict in conflicts) {
            appendAudit(
                DiagLog.line(
                    "bond_claim_conflict",
                    "gameDay" to gameDay,
                    "pair" to "${conflict.pair.heroA.value}:${conflict.pair.heroB.value}",
                    "claims" to conflict.claims.map { it.name }.sorted().joinToString(","),
                    "winner" to conflict.winner?.name,
                ),
            )
        }
    }

    fun onOutgoing(diff: NativeOutgoingSyncDiff) {
        if (diff.legacyNegativeSweeps == 0 && diff.legacyPositiveFloors == 0 && diff.revokedGhostBonds == 0 &&
            diff.liveDrops == 0 && diff.liveRises == 0 && diff.normalizedUnmarriedLovers == 0 &&
            diff.restoredHostileStances == 0
        ) {
            return
        }
        appendAudit(
            DiagLog.line(
                "native_outgoing_reconcile",
                "gameDay" to gameDay,
                "legacyNegativeSweeps" to diff.legacyNegativeSweeps,
                "legacyPositiveFloors" to diff.legacyPositiveFloors,
                "revokedGhostBonds" to diff.revokedGhostBonds,
                "restoredHostileStances" to diff.restoredHostileStances,
                "liveDrops" to diff.liveDrops,
                "liveRises" to diff.liveRises,
                "keptNativeBonds" to diff.keptNativeBonds,
                "normalizedUnmarriedLovers" to diff.normalizedUnmarriedLovers,
            ),
        )
    }

    fun onCrushCleared(clearedHeroIds: List<HeroId>) {
        if (clearedHeroIds.isEmpty()) return
        appendAudit(
            DiagLog.line(
                "player_crush_reconcile",
                "gameDay" to gameDay,
                "clearedCount" to clearedHeroIds.size,
                "clearedHeroIds" to clearedHeroIds.joinToString(",") { it.value },
            ),
        )
    }

    fun onKinshipPlan(planned: List<PlannedKinshipRepair>) {
        if (!log.isDebugEnabled || planned.isEmpty()) return
        for (item in planned) {
            log.debug(formatPlannedRepair(gameDay, item))
        }
    }

    fun onKinshipCommitted(pair: HeroPair, bond: BondType) {
        appendAudit(
            DiagLog.line(
                "kinship_repair_committed",
                "gameDay" to gameDay,
                "pair" to "${pair.heroA.value}:${pair.heroB.value}",
                "bond" to bond.name,
                "reason" to "confirmed_kinship",
            ),
        )
    }

    fun onKinshipQueued(command: RevokeRelationCommand) {
        appendAudit(
            DiagLog.line(
                "kinship_repair_queued",
                "gameDay" to gameDay,
                "commandId" to command.commandId.value,
                "pair" to "${command.pair.heroA.value}:${command.pair.heroB.value}",
                "bond" to command.relation.name,
                "reason" to "confirmed_kinship",
            ),
        )
    }

    fun onProposalWithdrawn(
        commandId: CommandId,
        heroA: HeroId,
        heroB: HeroId,
        kind: ProposalKind,
        check: ProposalFamilyCheck,
    ) {
        appendAudit(
            DiagLog.line(
                "proposal_withdrawn",
                "route" to "day_tick",
                "commandId" to commandId.value,
                "pair" to listOf(heroA.value, heroB.value).sorted().joinToString(":"),
                "kind" to kind.name,
                "decision" to check.decision.name,
                "reason" to check.reason,
                "sources" to check.sources.joinToString(",") { it.name },
                "gameDay" to gameDay,
            ),
        )
    }

    internal companion object {
        fun defaultFormatPlannedRepair(gameDay: Int, item: PlannedKinshipRepair): String =
            DiagLog.line(
                "kinship_repair_planned",
                "gameDay" to gameDay,
                "bond" to item.bond.name,
                "native" to item.native,
            )
    }
}
