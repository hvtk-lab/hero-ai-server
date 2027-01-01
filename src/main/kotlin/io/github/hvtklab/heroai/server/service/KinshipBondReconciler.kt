package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.FamilyKinshipResolver.PreparedFamilyGraph.SharedChildResult
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipKind
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.NativeSocialRules
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationStatus
import io.github.hvtklab.heroai.server.domain.social.model.defaultStage
import io.github.hvtklab.heroai.server.infra.database.entity.SpecialRelationEntity
import io.github.hvtklab.heroai.server.logging.DiagLog

/** Projected effects for the policy tests and local closure. Native changes are staged until verified. */
internal data class KinshipReconcileDiff(
    val updatedRelationships: List<Relationship> = emptyList(),
    val endings: List<SpecialRelationEnding> = emptyList(),
    val commands: List<RevokeRelationCommand> = emptyList(),
    val auditLines: List<String> = emptyList(),
    val repairs: Map<HeroPair, KinshipRepair> = emptyMap(),
) {
    val isEmpty: Boolean
        get() = updatedRelationships.isEmpty() && endings.isEmpty() && commands.isEmpty()
}

/**
 * Reconciles legacy NPC-to-NPC bonds contradicted by **confirmed** `#66` or verified curated genealogy
 * kinship paths (#68, R1/R4/R5 + shared-child policy).
 *
 * Guarantees:
 * - Never revokes bonds involving [playerHeroId].
 * - Never mutates any active `SPOUSE` bond.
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
    ): KinshipReconcileDiff {
        val heroById = heroes.associateBy { it.heroId }
        val candidates = linkedMapOf<HeroPair, MutableSet<SpecialRelationType>>()
        fun observe(pair: HeroPair, role: SpecialRelationType?) {
            if (role != null && (role in revocableRoles || role == SpecialRelationType.SPOUSE)) {
                candidates.getOrPut(pair) { linkedSetOf() }.add(role)
            }
        }
        relationships.forEach { (pair, rel) -> observe(pair, rel.specialRole) }
        val rowsByPair = activeSpecialRows.filter { !it.isReverted && it.status == SpecialRelationStatus.ACTIVE }
            .groupBy { HeroPair.of(HeroId(it.ownerId), HeroId(it.partnerId)) }
        for ((pair, rows) in rowsByPair) rows.forEach { observe(pair, it.role) }
        for (hero in heroes) {
            val social = hero.nativeSocial ?: continue
            social.mutableBonds?.forEach { (other, bonds) ->
                if (other != hero.heroId) bonds.forEach { observe(HeroPair.of(hero.heroId, other), it.toSpecialRelationType()) }
            }
            social.specialRelations?.forEach { (other, role) ->
                if (other != hero.heroId) observe(HeroPair.of(hero.heroId, other), role)
            }
        }

        if (candidates.isEmpty()) return KinshipReconcileDiff()

        val updatedRelationships = mutableListOf<Relationship>()
        val endings = mutableListOf<SpecialRelationEnding>()
        val commands = mutableListOf<RevokeRelationCommand>()
        val auditLines = mutableListOf<String>()
        val repairs = linkedMapOf<HeroPair, KinshipRepair>()
        for ((pair, roles) in candidates) {
            if (playerHeroId in pair.toList() || pair in pendingBondPairs) continue
            if (SpecialRelationType.SPOUSE in roles) continue // Native separation remains unsupported.
            val paths = familyEvidence.prohibitedPaths(pair.heroA.value, pair.heroB.value)
            if (paths.isEmpty()) continue
            val heroA = heroById[pair.heroA] ?: continue
            val heroB = heroById[pair.heroB] ?: continue
            val existing = relationships[pair]
            val rows = rowsByPair[pair].orEmpty()
            val mapA = heroA.nativeSocial?.mutableBonds
            val mapB = heroB.nativeSocial?.mutableBonds
            val native = buildSet {
                mapA?.get(pair.heroB)?.forEach { add(it.toSpecialRelationType()) }
                mapB?.get(pair.heroA)?.forEach { add(it.toSpecialRelationType()) }
                heroA.nativeSocial?.specialRelations?.get(pair.heroB)?.let { if (it in revocableRoles) add(it) }
                heroB.nativeSocial?.specialRelations?.get(pair.heroA)?.let { if (it in revocableRoles) add(it) }
            }
            // Process one exact bond per snapshot. A concurrent romance keeps its own lifecycle.
            val role = when {
                SpecialRelationType.SWORN_BOND in roles -> SpecialRelationType.SWORN_BOND
                else -> native.firstOrNull() ?: roles.first()
            }
            val present = role in native
            if (!present && (mapA == null || mapB == null)) continue
            if (role in romanticRoles) {
                val childrenA = heroA.nativeSocial?.liveFamily?.children ?: continue
                val childrenB = heroB.nativeSocial?.liveFamily?.children ?: continue
                if (childrenA.any { it in childrenB }) continue
                val status = familyEvidence.graph.sharedChildStatus(pair.heroA.value, pair.heroB.value, liveListsReadNow = true)
                if (status != SharedChildResult.ABSENT) continue
            }
            val retained = (roles - role).firstOrNull { it in romanticRoles }
            val matching = rows.filter { it.role == role }
            val otherRole = existing?.specialRole?.takeIf { it != role && it in romanticRoles } ?: retained
            fun blood(owner: HeroSnapshot, target: HeroSnapshot): SpecialRelationType? =
                owner.nativeSocial?.specialRelations?.get(target.heroId)?.takeIf { it.isBloodRelative }
                    ?: rows.firstOrNull { it.ownerId == owner.heroId.value && it.role.isBloodRelative }?.role
                    ?: familyEvidence.graph.directBloodRole(owner.heroId.value, target.heroId.value, target.gender)

            val forward = blood(heroA, heroB)
            val reverse = blood(heroB, heroA)
            val direct = forward != null || reverse != null || paths.any {
                it.kind == FamilyKinshipKind.PARENT || it.kind == FamilyKinshipKind.CHILD || it.kind == FamilyKinshipKind.SIBLING
            }
            val cap = !direct && otherRole == null
            val opposite = NativeSocialRules.isOppositeSex(heroA, heroB)
            fun stage(points: Int) = otherRole?.defaultStage()
                ?: if (direct) RelationStage.SAME_BLOOD else FriendshipStages.stageForPoints(points, opposite)
            val repair = KinshipRepair(
                role, matching.map { it.id }, otherRole ?: forward, reverse,
                stage(existing?.aToB?.total ?: 0), stage(existing?.bToA?.total ?: 0),
                existing?.specialRole, direct && otherRole == null,
            )
            repairs[pair] = repair
            matching.forEach { endings += SpecialRelationEnding(it.id, SpecialRelationEndReason.REVOKED_KINSHIP, gameDay) }
            if (existing != null && (existing.specialRole == role || existing.specialRole == null)) {
                updatedRelationships += existing.copy(
                    specialRole = repair.replacement,
                    aToB = existing.aToB.copy(stage = repair.stageA, capAtBestFriend = cap),
                    bToA = existing.bToA.copy(stage = repair.stageB, capAtBestFriend = cap),
                )
            }
            if (present) {
                commands += RevokeRelationCommand(
                    commandId = nextCommandId(), pair = pair, relation = requireNotNull(role.toBondTypeOrNull()),
                    restoredLevelAToB = existing?.takeIf { cap }?.aToB?.total?.let(FriendshipStages::restoredFriendshipLevel),
                    restoredLevelBToA = existing?.takeIf { cap }?.bToA?.total?.let(FriendshipStages::restoredFriendshipLevel),
                )
            }
            auditLines += DiagLog.line("kinship_repair_planned", "gameDay" to gameDay, "role" to role.name, "native" to present)
        }

        return KinshipReconcileDiff(
            updatedRelationships = updatedRelationships,
            endings = endings,
            commands = commands,
            auditLines = auditLines,
            repairs = repairs,
        )
    }
}
