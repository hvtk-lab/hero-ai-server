package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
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
 * Reconciles legacy NPC-to-NPC non-spouse bonds (`SWORN_BOND`, `BELOVED`, `LOVER`) contradicted by
 * **confirmed** `#66` or verified `cao-v1` kinship paths (F6: `D2 = B`, `D3 = A`).
 *
 * Guarantees:
 * - Never revokes bonds involving [playerHeroId].
 * - Never revokes any `SPOUSE` bond (DB `relationships`, active `special_relations`, or native).
 * - Fires only on confirmed kinship paths — never on disputed/uncertain paths or shared clan/surname alone.
 * - Preserves directional affinity metrics (`aToB.metrics` / `bToA.metrics`).
 * - First-class native blood roles restore `specialRole` + `SAME_BLOOD` with `null` restored levels.
 * - Extended/curated kinship sets `specialRole = null`, caps stage at friendship tier, and passes positive
 *   directional [RelationLevel] values (`ACQUAINTED`..`BEST_FRIEND`) in [RevokeRelationCommand].
 */
internal object KinshipBondReconciler {
    private val revocableRoles = setOf(
        SpecialRelationType.SWORN_BOND,
        SpecialRelationType.BELOVED,
        SpecialRelationType.LOVER,
    )

    fun reconcile(
        playerHeroId: HeroId,
        gameDay: Int,
        heroes: List<HeroSnapshot>,
        relationships: Map<HeroPair, Relationship>,
        activeSpecialRows: List<SpecialRelationEntity>,
        familyEvidence: PreparedFamilyEvidence,
        pendingBondPairs: Set<HeroPair>,
        nextCommandId: () -> CommandId,
    ): KinshipReconcileDiff {
        val heroById = heroes.associateBy { it.heroId }
        val candidates = linkedMapOf<HeroPair, SpecialRelationType>()

        for ((pair, rel) in relationships) {
            val role = rel.specialRole ?: continue
            if (role in revocableRoles) candidates.putIfAbsent(pair, role)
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

        val updatedRelationships = mutableListOf<Relationship>()
        val endings = mutableListOf<SpecialRelationEnding>()
        val commands = mutableListOf<ServerCommand>()
        val auditLines = mutableListOf<String>()
        val endedRowIds = hashSetOf<Long>()
        val revokedPairs = hashSetOf<Pair<HeroPair, SpecialRelationType>>()

        for ((pair, role) in candidates) {
            // Player protection principle: never auto-revoke bonds involving the player.
            if (pair.heroA == playerHeroId || pair.heroB == playerHeroId) continue

            val existing = relationships[pair]
            // Spouse protection (D3 = A): never auto-revoke any active SPOUSE bond.
            if (existing?.specialRole == SpecialRelationType.SPOUSE) continue
            val nativeRoleA = heroById[pair.heroA]?.nativeSocial?.specialRelations?.get(pair.heroB)
            val nativeRoleB = heroById[pair.heroB]?.nativeSocial?.specialRelations?.get(pair.heroA)
            if (nativeRoleA == SpecialRelationType.SPOUSE || nativeRoleB == SpecialRelationType.SPOUSE) continue
            if (activeSpecialRows.any { row ->
                    !row.isReverted &&
                        row.status == SpecialRelationStatus.ACTIVE &&
                        row.role == SpecialRelationType.SPOUSE &&
                        HeroPair.of(HeroId(row.ownerId), HeroId(row.partnerId)) == pair
                }
            ) continue

            // Confirmed #66 / verified cao-v1 kinship only — never disputed or clan-only.
            val explanation = familyEvidence.explain(pair.heroA.value, pair.heroB.value)
            if (explanation.supportedPaths.isEmpty()) continue
            val kinds = explanation.supportedPaths.map { it.kind }.distinct()
            val kinshipReason = kinds.joinToString(",") { it.name }

            // 1. End active invalid special_relations rows for this pair.
            for (row in activeSpecialRows) {
                if (row.isReverted || row.status != SpecialRelationStatus.ACTIVE) continue
                if (row.role !in revocableRoles) continue
                if (HeroPair.of(HeroId(row.ownerId), HeroId(row.partnerId)) != pair) continue
                if (row.id > 0 && endedRowIds.add(row.id)) {
                    endings += SpecialRelationEnding(row.id, SpecialRelationEndReason.REVOKED_KINSHIP, gameDay)
                }
            }

            // 2. Restore direct blood role (null levels) OR cap extended/curated kin at friendship tier.
            val restoredBloodRole = findDirectBloodRole(pair, heroById, activeSpecialRows)
            val restoredLevelAToB: RelationLevel?
            val restoredLevelBToA: RelationLevel?
            if (restoredBloodRole != null) {
                restoredLevelAToB = null
                restoredLevelBToA = null
            } else {
                restoredLevelAToB = existing?.aToB?.total?.let(::restoredFriendshipLevel)
                restoredLevelBToA = existing?.bToA?.total?.let(::restoredFriendshipLevel)
            }

            if (existing != null && existing.specialRole in revocableRoles) {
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

            // 3. Emit idempotent RevokeRelationCommand guarded by pendingBondPairs.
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
                        restoredLevelAToB = restoredLevelAToB,
                        restoredLevelBToA = restoredLevelBToA,
                    )
                    queuedCommand = true
                }
            }

            auditLines += DiagLog.line(
                "kinship_bond_reconciled",
                "gameDay" to gameDay,
                "pair" to "${pair.heroA.value}:${pair.heroB.value}",
                "revokedRole" to role.name,
                "kinshipReason" to kinshipReason,
                "restoredBloodRole" to (restoredBloodRole?.name ?: "NONE"),
                "restoredLevelAToB" to (restoredLevelAToB?.name ?: "NONE"),
                "restoredLevelBToA" to (restoredLevelBToA?.name ?: "NONE"),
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

    private fun restoredFriendshipLevel(points: Int): RelationLevel? = when {
        points >= FriendshipStages.DEEP_BOND_THRESHOLD -> RelationLevel.BEST_FRIEND
        points >= FriendshipStages.CLOSE_FRIEND_THRESHOLD -> RelationLevel.GOOD_FRIEND
        points >= FriendshipStages.FRIEND_THRESHOLD -> RelationLevel.FRIEND
        points >= FriendshipStages.ACQUAINTANCE_THRESHOLD -> RelationLevel.ACQUAINTED
        else -> null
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
            !row.isReverted &&
                row.status == SpecialRelationStatus.ACTIVE &&
                row.role.isBloodRelative &&
                HeroPair.of(HeroId(row.ownerId), HeroId(row.partnerId)) == pair
        }?.role
    }
}
