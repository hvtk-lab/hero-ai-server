package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.KinshipGraph
import io.github.hvtklab.heroai.server.domain.social.model.NativeSocialRules
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationStatus
import io.github.hvtklab.heroai.server.domain.social.model.defaultStage
import io.github.hvtklab.heroai.server.infra.database.entity.SpecialRelationEntity
import io.github.hvtklab.heroai.server.logging.DiagLog

internal data class KinshipReconcileDiff(
    val updatedRelationships: List<Relationship> = emptyList(),
    val endings: List<SpecialRelationEnding> = emptyList(),
    val commands: List<ServerCommand> = emptyList(),
    val auditLines: List<String> = emptyList(),
) {
    val isEmpty: Boolean
        get() = updatedRelationships.isEmpty() && endings.isEmpty() && commands.isEmpty()
}

/**
 * Idempotent auto-reconcile pass that cleans up invalid kin/same-clan `SWORN_BOND`, `BELOVED`,
 * and `LOVER` rows in existing saves (both DB and live native storage via [RevokeRelationCommand]).
 *
 * Strictly preserves `SPOUSE` rows (including married-in clan spouses) and preserves earned
 * directional affinity metrics.
 */
internal object KinshipBondReconciler {
    private val revocableRoles = setOf(
        SpecialRelationType.SWORN_BOND,
        SpecialRelationType.BELOVED,
        SpecialRelationType.LOVER,
    )

    fun reconcile(
        gameDay: Int,
        heroes: List<HeroSnapshot>,
        relationships: Map<HeroPair, Relationship>,
        activeSpecialRows: List<SpecialRelationEntity>,
        kinshipGraph: KinshipGraph,
        pendingBondPairs: Set<HeroPair>,
        nextCommandId: () -> CommandId,
    ): KinshipReconcileDiff {
        val heroById = heroes.associateBy { it.heroId }
        val updatedRelationships = mutableListOf<Relationship>()
        val endings = mutableListOf<SpecialRelationEnding>()
        val commands = mutableListOf<ServerCommand>()
        val auditLines = mutableListOf<String>()
        val endedRowIds = hashSetOf<Long>()
        val revokedPairs = hashSetOf<Pair<HeroPair, SpecialRelationType>>()

        // Collect all candidate (pair, revocableRole) from DB relationships, active special_relations, and live native snapshots.
        val candidates = linkedMapOf<HeroPair, SpecialRelationType>()
        for ((pair, rel) in relationships) {
            val role = rel.specialRole
            if (role != null && role in revocableRoles) {
                candidates[pair] = role
            }
        }
        for (row in activeSpecialRows) {
            if (row.isReverted || row.status != SpecialRelationStatus.ACTIVE) continue
            if (row.role !in revocableRoles) continue
            val pair = HeroPair.of(HeroId(row.ownerId), HeroId(row.partnerId))
            candidates.putIfAbsent(pair, row.role)
        }
        for (hero in heroes) {
            val special = hero.nativeSocial?.specialRelations ?: continue
            for ((partnerId, role) in special) {
                if (partnerId == hero.heroId || role !in revocableRoles) continue
                val pair = HeroPair.of(hero.heroId, partnerId)
                candidates.putIfAbsent(pair, role)
            }
        }

        if (candidates.isEmpty()) return KinshipReconcileDiff()

        for ((pair, role) in candidates) {
            val reason = kinshipGraph.reasonLabel(pair.heroA, pair.heroB) ?: continue

            val existing = relationships[pair]
            // Never touch an active SPOUSE in DB or native storage.
            if (existing?.specialRole == SpecialRelationType.SPOUSE) continue
            val nativeRoleA = heroById[pair.heroA]?.nativeSocial?.specialRelations?.get(pair.heroB)
            val nativeRoleB = heroById[pair.heroB]?.nativeSocial?.specialRelations?.get(pair.heroA)
            if (nativeRoleA == SpecialRelationType.SPOUSE || nativeRoleB == SpecialRelationType.SPOUSE) continue

            // 1. End any active invalid special_relations rows for this pair.
            for (row in activeSpecialRows) {
                if (row.isReverted || row.status != SpecialRelationStatus.ACTIVE) continue
                if (row.role !in revocableRoles) continue
                if (HeroPair.of(HeroId(row.ownerId), HeroId(row.partnerId)) != pair) continue
                if (row.id > 0 && endedRowIds.add(row.id)) {
                    endings += SpecialRelationEnding(row.id, SpecialRelationEndReason.REVOKED_KINSHIP, gameDay)
                }
            }

            // 2. Restore Relationship.specialRole (direct blood if known, else null) and recalculate stage, keeping metrics.
            if (existing != null && existing.specialRole in revocableRoles) {
                val restoredBloodRole = findDirectBloodRole(pair, heroById, activeSpecialRows)
                val heroA = heroById[pair.heroA]
                val heroB = heroById[pair.heroB]
                val oppositeSex = NativeSocialRules.isOppositeSex(heroA, heroB)
                val nextStageA = restoredBloodRole?.defaultStage()
                    ?: FriendshipStages.stageForPoints(existing.aToB.total, oppositeSex)
                val nextStageB = restoredBloodRole?.defaultStage()
                    ?: FriendshipStages.stageForPoints(existing.bToA.total, oppositeSex)
                updatedRelationships += existing.copy(
                    specialRole = restoredBloodRole,
                    aToB = existing.aToB.copy(stage = nextStageA),
                    bToA = existing.bToA.copy(stage = nextStageB),
                )
            }

            // 3. Queue RevokeRelationCommand to clear live native storage (guarded by pendingBondPairs).
            val hasNativeBond = (nativeRoleA in revocableRoles) || (nativeRoleB in revocableRoles)
            val bothLive = pair.heroA in heroById && pair.heroB in heroById
            var queuedCommand = false
            if ((hasNativeBond || (existing?.specialRole in revocableRoles && bothLive)) &&
                pair !in pendingBondPairs &&
                revokedPairs.add(pair to role)
            ) {
                role.toBondTypeOrNull()?.let { bondType ->
                    commands += RevokeRelationCommand(
                        commandId = nextCommandId(),
                        pair = pair,
                        relation = bondType,
                    )
                    queuedCommand = true
                }
            }

            auditLines += DiagLog.line(
                "kinship_bond_reconciled",
                "gameDay" to gameDay,
                "pair" to "${pair.heroA.value}:${pair.heroB.value}",
                "revokedRole" to role.name,
                "kinshipReason" to reason,
                "queuedCommand" to queuedCommand,
            )
        }

        return KinshipReconcileDiff(
            updatedRelationships = updatedRelationships,
            endings = endings,
            commands = commands,
            auditLines = auditLines,
        )
    }

    private fun findDirectBloodRole(
        pair: HeroPair,
        heroById: Map<HeroId, HeroSnapshot>,
        activeSpecialRows: List<SpecialRelationEntity>,
    ): SpecialRelationType? {
        heroById[pair.heroA]?.nativeSocial?.specialRelations?.get(pair.heroB)
            ?.takeIf { it.isBloodRelative }
            ?.let { return it }
        heroById[pair.heroB]?.nativeSocial?.specialRelations?.get(pair.heroA)
            ?.takeIf { it.isBloodRelative }
            ?.let { return it }
        return activeSpecialRows.firstOrNull { row ->
            !row.isReverted && row.role.isBloodRelative &&
                HeroPair.of(HeroId(row.ownerId), HeroId(row.partnerId)) == pair
        }?.role
    }
}
