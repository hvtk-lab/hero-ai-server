package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.FamilyKinshipResolver.PreparedFamilyGraph.SharedChildResult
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
    val reconciledPairs: Set<HeroPair> = emptySet(),
) {
    val isEmpty: Boolean
        get() = updatedRelationships.isEmpty() && endings.isEmpty() && commands.isEmpty()
}

/**
 * Reconciles legacy NPC-to-NPC bonds contradicted by **confirmed** `#66` or verified `cao-v1`
 * kinship paths (#68, R1/R4/R5 + shared-child policy).
 *
 * Guarantees:
 * - Never revokes bonds involving [playerHeroId].
 * - Never mutates any active `SPOUSE` bond while [supportsSpouseSeparation] is `false`.
 * - For `LOVER`/`BELOVED`: preserves when shared child is `PRESENT`, defers when `UNKNOWN`,
 *   repairs only when shared child is confirmed `ABSENT`.
 * - For `SWORN_BOND`: ends once with `REVOKED_KINSHIP` regardless of shared-child evidence.
 * - Scans `nativeSocial.mutableBonds` alongside `specialRelations`, `relationships`, and
 *   `activeSpecialRows` so blood roles never hide concurrent mutable bonds (R4).
 * - Derives direct blood roles from confirmed `PreparedFamilyGraph` paths when absent from scalar
 *   roles, restoring `SAME_BLOOD` in both directions with `null` restored levels.
 * - Extended/curated kinship caps at `BEST_FRIEND` via [FriendshipStages.restoredFriendshipLevel].
 * - Closes stale local rows with `REVOKED_KINSHIP` and no native command when complete native
 *   observations confirm the bond is already absent; unavailable observations never end a bond.
 */
internal object KinshipBondReconciler {
    private val revocableRoles = setOf(
        SpecialRelationType.SWORN_BOND,
        SpecialRelationType.BELOVED,
        SpecialRelationType.LOVER,
    )

    private val romanticRoles = setOf(
        SpecialRelationType.SPOUSE,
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
        supportsSpouseSeparation: Boolean = false,
    ): KinshipReconcileDiff {
        val heroById = heroes.associateBy { it.heroId }
        val candidates = linkedMapOf<HeroPair, SpecialRelationType>()

        for ((pair, rel) in relationships) {
            val role = rel.specialRole ?: continue
            if (role in revocableRoles || role == SpecialRelationType.SPOUSE) {
                candidates.putIfAbsent(pair, role)
            }
        }
        for (row in activeSpecialRows) {
            if (row.isReverted || row.status != SpecialRelationStatus.ACTIVE) continue
            if (row.role !in revocableRoles && row.role != SpecialRelationType.SPOUSE) continue
            val pair = HeroPair.of(HeroId(row.ownerId), HeroId(row.partnerId))
            candidates.putIfAbsent(pair, row.role)
        }
        for (hero in heroes) {
            val social = hero.nativeSocial ?: continue
            social.mutableBonds?.forEach { (partnerId, bonds) ->
                if (partnerId == hero.heroId) return@forEach
                val pair = HeroPair.of(hero.heroId, partnerId)
                for (bond in bonds) {
                    val role = bond.toSpecialRelationType()
                    // Prefer SPOUSE if concurrent so spouse gate is never bypassed.
                    if (role == SpecialRelationType.SPOUSE) {
                        candidates[pair] = SpecialRelationType.SPOUSE
                    } else {
                        candidates.putIfAbsent(pair, role)
                    }
                }
            }
            social.specialRelations?.forEach { (partnerId, role) ->
                if (partnerId == hero.heroId) return@forEach
                if (role !in revocableRoles && role != SpecialRelationType.SPOUSE) return@forEach
                val pair = HeroPair.of(hero.heroId, partnerId)
                if (role == SpecialRelationType.SPOUSE) {
                    candidates[pair] = SpecialRelationType.SPOUSE
                } else {
                    candidates.putIfAbsent(pair, role)
                }
            }
        }

        if (candidates.isEmpty()) return KinshipReconcileDiff()

        val updatedRelationships = mutableListOf<Relationship>()
        val endings = mutableListOf<SpecialRelationEnding>()
        val commands = mutableListOf<ServerCommand>()
        val auditLines = mutableListOf<String>()
        val endedRowIds = hashSetOf<Long>()
        val revokedPairs = hashSetOf<Pair<HeroPair, SpecialRelationType>>()
        val reconciledPairs = linkedSetOf<HeroPair>()

        for ((pair, role) in candidates) {
            // Player protection principle: never auto-revoke bonds involving the player.
            if (pair.heroA == playerHeroId || pair.heroB == playerHeroId) continue

            // Confirmed #66 / verified cao-v1 kinship only — never disputed or clan-only.
            val explanation = familyEvidence.explain(pair.heroA.value, pair.heroB.value)
            if (explanation.supportedPaths.isEmpty()) continue
            val kinshipReason = explanation.supportedPaths.map { it.kind }.distinct().joinToString(",") { it.name }

            val existing = relationships[pair]
            val heroA = heroById[pair.heroA]
            val heroB = heroById[pair.heroB]
            val nativeSpecialA = heroA?.nativeSocial?.specialRelations?.get(pair.heroB)
            val nativeSpecialB = heroB?.nativeSocial?.specialRelations?.get(pair.heroA)
            val mutableA = heroA?.nativeSocial?.mutableBonds?.get(pair.heroB).orEmpty()
            val mutableB = heroB?.nativeSocial?.mutableBonds?.get(pair.heroA).orEmpty()

            val isActiveSpouse = existing?.specialRole == SpecialRelationType.SPOUSE ||
                nativeSpecialA == SpecialRelationType.SPOUSE ||
                nativeSpecialB == SpecialRelationType.SPOUSE ||
                BondType.SPOUSE in mutableA ||
                BondType.SPOUSE in mutableB ||
                activeSpecialRows.any { row ->
                    !row.isReverted &&
                        row.status == SpecialRelationStatus.ACTIVE &&
                        row.role == SpecialRelationType.SPOUSE &&
                        HeroPair.of(HeroId(row.ownerId), HeroId(row.partnerId)) == pair
                }

            // Spouse separation remains disabled until natively verified with save/reload proof.
            if (isActiveSpouse) {
                if (!supportsSpouseSeparation) {
                    val childStatus = familyEvidence.sharedChildStatus(pair.heroA.value, pair.heroB.value)
                    auditLines += DiagLog.line(
                        "kinship_bond_preserved",
                        "gameDay" to gameDay,
                        "pair" to "${pair.heroA.value}:${pair.heroB.value}",
                        "role" to "SPOUSE",
                        "kinshipReason" to kinshipReason,
                        "sharedChild" to childStatus.name,
                        "reason" to "spouse_separation_disabled",
                    )
                }
                continue
            }

            if (role !in revocableRoles) continue

            // Shared-child policy for LOVER / BELOVED. SWORN_BOND ends regardless of child evidence.
            if (role in romanticRoles) {
                val childStatus = familyEvidence.sharedChildStatus(pair.heroA.value, pair.heroB.value)
                when (childStatus) {
                    SharedChildResult.PRESENT -> {
                        auditLines += DiagLog.line(
                            "kinship_bond_preserved",
                            "gameDay" to gameDay,
                            "pair" to "${pair.heroA.value}:${pair.heroB.value}",
                            "role" to role.name,
                            "kinshipReason" to kinshipReason,
                            "sharedChild" to childStatus.name,
                            "reason" to "shared_child_protected",
                        )
                        continue
                    }
                    SharedChildResult.UNKNOWN -> {
                        auditLines += DiagLog.line(
                            "kinship_bond_deferred",
                            "gameDay" to gameDay,
                            "pair" to "${pair.heroA.value}:${pair.heroB.value}",
                            "role" to role.name,
                            "kinshipReason" to kinshipReason,
                            "sharedChild" to childStatus.name,
                            "reason" to "shared_child_unknown",
                        )
                        continue
                    }
                    SharedChildResult.ABSENT -> Unit
                }
            }

            // Determine native bond presence vs complete absence vs unavailable.
            val hasNativeBond = (nativeSpecialA in revocableRoles) ||
                (nativeSpecialB in revocableRoles) ||
                mutableA.any { it != BondType.SPOUSE } ||
                mutableB.any { it != BondType.SPOUSE }
            val hasCompleteMutableA = heroA?.nativeSocial?.mutableBonds != null
            val hasCompleteMutableB = heroB?.nativeSocial?.mutableBonds != null
            val hasCompleteSpecialA = heroA?.nativeSocial?.specialRelations != null
            val hasCompleteSpecialB = heroB?.nativeSocial?.specialRelations != null
            val nativeConfirmedAbsent = !hasNativeBond &&
                hasCompleteMutableA && hasCompleteMutableB
            val nativeUnavailable = !hasNativeBond &&
                (!hasCompleteMutableA && !hasCompleteSpecialA) &&
                (!hasCompleteMutableB && !hasCompleteSpecialB)

            // Unavailable observations alone must never end a bond.
            if (nativeUnavailable && existing?.specialRole !in revocableRoles) continue
            if (nativeUnavailable) {
                auditLines += DiagLog.line(
                    "kinship_bond_deferred",
                    "gameDay" to gameDay,
                    "pair" to "${pair.heroA.value}:${pair.heroB.value}",
                    "role" to role.name,
                    "kinshipReason" to kinshipReason,
                    "reason" to "native_observation_unavailable",
                )
                continue
            }

            reconciledPairs += pair

            // 1. End active invalid special_relations rows for this pair with REVOKED_KINSHIP.
            for (row in activeSpecialRows) {
                if (row.isReverted || row.status != SpecialRelationStatus.ACTIVE) continue
                if (row.role !in revocableRoles) continue
                if (HeroPair.of(HeroId(row.ownerId), HeroId(row.partnerId)) != pair) continue
                if (row.id > 0 && endedRowIds.add(row.id)) {
                    endings += SpecialRelationEnding(row.id, SpecialRelationEndReason.REVOKED_KINSHIP, gameDay)
                }
            }

            // 2. Restore direct blood role from native/DB/confirmed graph (null levels),
            //    or cap extended/curated kin at BEST_FRIEND via FriendshipStages.
            val restoredBloodRole = findDirectBloodRole(pair, heroById, activeSpecialRows, familyEvidence)
            val restoredLevelAToB: RelationLevel?
            val restoredLevelBToA: RelationLevel?
            if (restoredBloodRole != null) {
                restoredLevelAToB = null
                restoredLevelBToA = null
            } else {
                restoredLevelAToB = existing?.aToB?.total?.let(FriendshipStages::restoredFriendshipLevel)
                restoredLevelBToA = existing?.bToA?.total?.let(FriendshipStages::restoredFriendshipLevel)
            }

            if (existing != null && existing.specialRole in revocableRoles) {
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

            // 3. Emit idempotent RevokeRelationCommand only when native bond is present or legacy
            //    Bridge omitted mutableBonds (so a blood role in specialRelations could hide it).
            val bothLive = heroA != null && heroB != null
            val shouldQueueNative = hasNativeBond ||
                (!nativeConfirmedAbsent && existing?.specialRole in revocableRoles && bothLive)
            var queuedCommand = false
            if (shouldQueueNative &&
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
                "nativeConfirmedAbsent" to nativeConfirmedAbsent,
                "queuedCommand" to queuedCommand,
            )
        }

        return KinshipReconcileDiff(
            updatedRelationships = updatedRelationships,
            endings = endings,
            commands = commands,
            auditLines = auditLines,
            reconciledPairs = reconciledPairs,
        )
    }

    private fun findDirectBloodRole(
        pair: HeroPair,
        heroById: Map<HeroId, HeroSnapshot>,
        activeSpecialRows: List<SpecialRelationEntity>,
        familyEvidence: PreparedFamilyEvidence,
    ): SpecialRelationType? {
        heroById[pair.heroA]?.nativeSocial?.specialRelations?.get(pair.heroB)
            ?.takeIf { it.isBloodRelative }
            ?.let { return it }
        heroById[pair.heroB]?.nativeSocial?.specialRelations?.get(pair.heroA)
            ?.takeIf { it.isBloodRelative }
            ?.let { return it }
        activeSpecialRows.firstOrNull { row ->
            !row.isReverted &&
                row.status == SpecialRelationStatus.ACTIVE &&
                row.role.isBloodRelative &&
                HeroPair.of(HeroId(row.ownerId), HeroId(row.partnerId)) == pair
        }?.role?.let { return it }

        val genderB = heroById[pair.heroB]?.gender ?: HeroGender.UNKNOWN
        return familyEvidence.graph.directBloodRole(pair.heroA.value, pair.heroB.value, genderB)
    }
}
