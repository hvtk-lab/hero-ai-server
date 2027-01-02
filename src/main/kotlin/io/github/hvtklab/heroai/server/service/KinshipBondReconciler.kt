package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.server.domain.social.FamilyKinshipResolver.PreparedFamilyGraph.SharedChildResult
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipKind
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.NativeSocialRules
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.RomanceObservation
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.domain.social.model.defaultStage
import io.github.hvtklab.heroai.server.domain.social.model.isPresent
import io.github.hvtklab.heroai.server.domain.social.model.isRomantic
import io.github.hvtklab.heroai.server.domain.social.model.observeRomanceToward
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity

internal data class PlannedKinshipRepair(
    val bond: BondType,
    val native: Boolean,
)

/** Projected effects for policy tests and local closure. Native changes are staged until verified. */
internal data class KinshipReconcileDiff(
    val updatedRelationships: List<Relationship> = emptyList(),
    val endings: List<SocialBondEnding> = emptyList(),
    val commands: List<RevokeRelationCommand> = emptyList(),
    val plannedRepairs: List<PlannedKinshipRepair> = emptyList(),
    val repairs: Map<HeroPair, KinshipRepair> = emptyMap(),
) {
    val isEmpty: Boolean
        get() = updatedRelationships.isEmpty() && endings.isEmpty() && commands.isEmpty()
}

/**
 * Reconciles NPC-to-NPC mutable bonds contradicted by **confirmed** `#66` or verified curated
 * genealogy kinship paths (`#81` + `#68` shared-child policy).
 *
 * Uses raw `nativeSocial.bonds` evidence alongside canonical `social_bonds` episodes so priority
 * resolution never hides a concurrent prohibited bond (B03/B04/B05, P04).
 */
internal object KinshipBondReconciler {
    private val revocableBonds = setOf(
        BondType.SWORN_BOND,
        BondType.BELOVED,
        BondType.LOVER,
    )

    fun reconcile(
        playerHeroId: HeroId,
        gameDay: Int,
        heroes: List<HeroSnapshot>,
        relationships: Map<HeroPair, Relationship>,
        activeBondEpisodes: List<SocialBondEntity>,
        familyEvidence: PreparedFamilyEvidence,
        pendingBondPairs: Set<HeroPair>,
        nextCommandId: () -> CommandId,
    ): KinshipReconcileDiff {
        val heroById = heroes.associateBy { it.heroId }
        val candidates = linkedMapOf<HeroPair, MutableSet<BondType>>()
        fun observe(pair: HeroPair, bond: BondType?) {
            if (bond != null && (bond in revocableBonds || bond == BondType.SPOUSE)) {
                candidates.getOrPut(pair) { linkedSetOf() }.add(bond)
            }
        }
        val episodesByPair = activeBondEpisodes
            .filter { !it.isReverted && it.status == SocialBondStatus.ACTIVE }
            .groupBy { HeroPair.of(HeroId(it.heroAId), HeroId(it.heroBId)) }
        for ((pair, eps) in episodesByPair) eps.forEach { observe(pair, it.bondType) }
        relationships.forEach { (pair, rel) -> observe(pair, rel.bond) }

        for (hero in heroes) {
            val bonds = hero.nativeSocial?.bonds ?: continue
            bonds.sworn?.forEach { other ->
                if (other != hero.heroId) observe(HeroPair.of(hero.heroId, other), BondType.SWORN_BOND)
            }
            bonds.romance?.forEach { (other, bond) ->
                if (other != hero.heroId) observe(HeroPair.of(hero.heroId, other), bond)
            }
            bonds.spouse?.forEach { other ->
                if (other != hero.heroId) observe(HeroPair.of(hero.heroId, other), BondType.SPOUSE)
            }
        }

        if (candidates.isEmpty()) return KinshipReconcileDiff()

        val updatedRelationships = mutableListOf<Relationship>()
        val endings = mutableListOf<SocialBondEnding>()
        val commands = mutableListOf<RevokeRelationCommand>()
        val plannedRepairs = mutableListOf<PlannedKinshipRepair>()
        val repairs = linkedMapOf<HeroPair, KinshipRepair>()

        for ((pair, bonds) in candidates) {
            if (playerHeroId in pair.toList() || pair in pendingBondPairs) continue
            if (familyEvidence.identities.isQuarantined(pair.heroA.value) ||
                familyEvidence.identities.isQuarantined(pair.heroB.value)
            ) {
                continue
            }
            if (BondType.SPOUSE in bonds) continue // Native spouse separation stays disabled.
            val paths = familyEvidence.prohibitedPathsForWrite(pair.heroA.value, pair.heroB.value)
            if (paths.isEmpty()) continue
            val heroA = heroById[pair.heroA] ?: continue
            val heroB = heroById[pair.heroB] ?: continue
            val existing = relationships[pair]
            val episodes = episodesByPair[pair].orEmpty()

            val bondsA = heroA.nativeSocial?.bonds
            val bondsB = heroB.nativeSocial?.bonds
            val romA = bondsA.observeRomanceToward(pair.heroB)
            val romB = bondsB.observeRomanceToward(pair.heroA)
            val hasUnclassifiedRomance = romA is RomanceObservation.Unclassified || romB is RomanceObservation.Unclassified
            val nativeRevocable = buildSet {
                if (bondsA?.sworn?.contains(pair.heroB) == true || bondsB?.sworn?.contains(pair.heroA) == true) {
                    add(BondType.SWORN_BOND)
                }
                (romA as? RomanceObservation.Classified)?.bondType?.takeIf { it in revocableBonds }?.let(::add)
                (romB as? RomanceObservation.Classified)?.bondType?.takeIf { it in revocableBonds }?.let(::add)
            }
            val targetBond = when {
                BondType.SWORN_BOND in bonds -> BondType.SWORN_BOND
                else -> nativeRevocable.firstOrNull() ?: bonds.first()
            }
            val present = targetBond in nativeRevocable
            if (!present) {
                if (targetBond.isRomantic) {
                    // R2: Unclassified romance means romance IS still present without subtype proof -> defer!
                    // Local closure requires both directions to explicitly confirm romance Absent.
                    if (hasUnclassifiedRomance || romA != RomanceObservation.Absent || romB != RomanceObservation.Absent) {
                        continue
                    }
                } else {
                    val aSlotReadable = bondsA?.sworn != null
                    val bSlotReadable = bondsB?.sworn != null
                    if (!aSlotReadable || !bSlotReadable) continue
                }
            }

            if (targetBond.isRomantic) {
                val childrenA = heroA.nativeSocial?.liveFamily?.children ?: continue
                val childrenB = heroB.nativeSocial?.liveFamily?.children ?: continue
                if (childrenA.any { it in childrenB }) continue
                val status = familyEvidence.graph.sharedChildStatus(pair.heroA.value, pair.heroB.value, liveListsReadNow = true)
                if (status != SharedChildResult.ABSENT) continue
            }

            val retainedRomance = (bonds - targetBond).firstOrNull { it.isRomantic }
            val matching = episodes.filter { it.bondType == targetBond }
            val otherBond = existing?.bond?.takeIf { it != targetBond && it.isRomantic } ?: retainedRomance
            val hasAnyRetainedRomance = otherBond != null || (!targetBond.isRomantic && (romA.isPresent || romB.isPresent))
            val direct = paths.any {
                it.kind == FamilyKinshipKind.PARENT ||
                    it.kind == FamilyKinshipKind.CHILD ||
                    it.kind == FamilyKinshipKind.SIBLING
            }
            val cap = !direct && !hasAnyRetainedRomance
            val opposite = NativeSocialRules.isOppositeSex(heroA, heroB)
            fun stage(points: Int) = otherBond?.defaultStage()
                ?: if (direct) RelationStage.SAME_BLOOD else FriendshipStages.stageForPoints(points, opposite)

            val repair = KinshipRepair(
                bond = targetBond,
                episodeIds = matching.map { it.id },
                expectedBond = existing?.bond,
                stageA = stage(existing?.aToB?.total ?: 0),
                stageB = stage(existing?.bToA?.total ?: 0),
                direct = direct && otherBond == null,
            )
            repairs[pair] = repair
            matching.forEach { endings += SocialBondEnding(it.id, SocialBondEndReason.REVOKED_KINSHIP, gameDay) }
            if (existing != null && (existing.bond == targetBond || existing.bond == null)) {
                updatedRelationships += existing.copy(
                    bond = otherBond,
                    aToB = existing.aToB.copy(stage = repair.stageA, capAtBestFriend = cap),
                    bToA = existing.bToA.copy(stage = repair.stageB, capAtBestFriend = cap),
                )
            }
            if (present) {
                commands += RevokeRelationCommand(
                    commandId = nextCommandId(),
                    pair = pair,
                    relation = targetBond,
                    restoredLevelAToB = existing?.takeIf { cap }?.aToB?.total?.let(FriendshipStages::restoredFriendshipLevel),
                    restoredLevelBToA = existing?.takeIf { cap }?.bToA?.total?.let(FriendshipStages::restoredFriendshipLevel),
                )
            }
            plannedRepairs += PlannedKinshipRepair(bond = targetBond, native = present)
        }

        return KinshipReconcileDiff(
            updatedRelationships = updatedRelationships,
            endings = endings,
            commands = commands,
            plannedRepairs = plannedRepairs,
            repairs = repairs,
        )
    }
}
