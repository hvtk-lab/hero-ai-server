package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.KinshipKind
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType

/** Directed kinship or spouse edge (`ownerId -> partnerId`), independent of DB entity types. */
data class DirectedKinshipEdge(
    val ownerId: HeroId,
    val partnerId: HeroId,
    val role: SpecialRelationType,
)

/**
 * Lightweight, immutable kinship and clan index for one evaluation pass (`O(H + E)` build, `O(deg)` lookup).
 *
 * Covers:
 * - Direct blood (`FATHER`, `MOTHER`, `CHILD`, `BROTHER`, `SISTER`, plus shared-parent half-siblings)
 * - Vertical ancestry (`GRANDPARENT` / `GRANDCHILD`, depth 2..3)
 * - Collateral elders/juniors (`UNCLE_AUNT` / `NEPHEW_NIECE`, including spouse of parent's sibling)
 * - Step-parents (`STEP_PARENT` / `STEP_CHILD` via living or deceased parent/spouse edges)
 * - First cousins (`FIRST_COUSIN`)
 * - In-laws (`PARENT_IN_LAW` / `CHILD_IN_LAW`)
 * - Same-clan same-surname (`CLANMATE`, keyed as `"{clanId}:{surname}"` from `GentryInfo.json`)
 */
class KinshipGraph private constructor(
    private val parentsOf: Map<HeroId, Set<HeroId>>,
    private val childrenOf: Map<HeroId, Set<HeroId>>,
    private val siblingsOf: Map<HeroId, Set<HeroId>>,
    private val spousesOf: Map<HeroId, Set<HeroId>>,
    private val directBloodPairs: Set<HeroPair>,
    private val clansOf: Map<HeroId, Set<String>>,
) {
    fun areDirectBlood(a: HeroId, b: HeroId): Boolean {
        if (a == b) return false
        if (HeroPair.of(a, b) in directBloodPairs) return true
        if (b in parentsOf[a].orEmpty() || b in childrenOf[a].orEmpty()) return true
        if (b in effectiveSiblings(a)) return true
        return false
    }

    /**
     * Classifies the closest extended kinship of [partner] relative to [viewer]
     * (e.g. `GRANDPARENT` means [partner] is [viewer]'s grandparent).
     * Returns `null` if they are direct 1-hop blood relatives or unrelated.
     */
    fun classifyExtended(viewer: HeroId, partner: HeroId): KinshipKind? {
        if (viewer == partner || areDirectBlood(viewer, partner)) return null

        if (isAncestor(ancestor = partner, descendant = viewer, minDepth = 2, maxDepth = MAX_VERTICAL_DEPTH)) {
            return KinshipKind.GRANDPARENT
        }
        if (isAncestor(ancestor = viewer, descendant = partner, minDepth = 2, maxDepth = MAX_VERTICAL_DEPTH)) {
            return KinshipKind.GRANDCHILD
        }

        if (isUncleOrAunt(elder = partner, junior = viewer)) return KinshipKind.UNCLE_AUNT
        if (isUncleOrAunt(elder = viewer, junior = partner)) return KinshipKind.NEPHEW_NIECE

        if (isStepParent(stepParent = partner, stepChild = viewer)) return KinshipKind.STEP_PARENT
        if (isStepParent(stepParent = viewer, stepChild = partner)) return KinshipKind.STEP_CHILD

        if (areFirstCousins(viewer, partner)) return KinshipKind.FIRST_COUSIN

        if (isParentInLaw(parentInLaw = partner, childInLaw = viewer)) return KinshipKind.PARENT_IN_LAW
        if (isParentInLaw(parentInLaw = viewer, childInLaw = partner)) return KinshipKind.CHILD_IN_LAW

        if (shareClan(viewer, partner)) return KinshipKind.CLANMATE

        return null
    }

    fun areKinOrSameClan(a: HeroId, b: HeroId): Boolean =
        a != b && (areDirectBlood(a, b) || classifyExtended(a, b) != null)

    fun reasonLabel(a: HeroId, b: HeroId): String? = when {
        a == b -> null
        areDirectBlood(a, b) -> "DIRECT_BLOOD"
        else -> classifyExtended(a, b)?.name
    }

    private fun effectiveSiblings(heroId: HeroId): Set<HeroId> {
        val explicit = siblingsOf[heroId]
        val parents = parentsOf[heroId]
        if (parents.isNullOrEmpty()) return explicit.orEmpty()
        val combined = hashSetOf<HeroId>()
        if (explicit != null) combined.addAll(explicit)
        for (parent in parents) {
            childrenOf[parent]?.let { combined.addAll(it) }
        }
        combined.remove(heroId)
        return combined
    }

    private fun isAncestor(ancestor: HeroId, descendant: HeroId, minDepth: Int, maxDepth: Int): Boolean {
        var frontier = parentsOf[descendant].orEmpty()
        if (frontier.isEmpty()) return false
        val visited = hashSetOf(descendant)
        var depth = 1
        while (frontier.isNotEmpty() && depth <= maxDepth) {
            if (depth >= minDepth && ancestor in frontier) return true
            visited.addAll(frontier)
            if (depth == maxDepth) break
            val next = hashSetOf<HeroId>()
            for (node in frontier) {
                for (parent in parentsOf[node].orEmpty()) {
                    if (parent !in visited) next += parent
                }
            }
            frontier = next
            depth++
        }
        return false
    }

    private fun isUncleOrAunt(elder: HeroId, junior: HeroId): Boolean {
        for (parent in parentsOf[junior].orEmpty()) {
            val parentSiblings = effectiveSiblings(parent)
            if (elder in parentSiblings) return true
            for (sib in parentSiblings) {
                if (elder in spousesOf[sib].orEmpty()) return true
            }
        }
        return false
    }

    private fun isStepParent(stepParent: HeroId, stepChild: HeroId): Boolean {
        val parents = parentsOf[stepChild].orEmpty()
        for (parent in parents) {
            if (stepParent in spousesOf[parent].orEmpty()) return true
        }
        return false
    }

    private fun areFirstCousins(a: HeroId, b: HeroId): Boolean {
        val parentsA = parentsOf[a].orEmpty()
        val parentsB = parentsOf[b].orEmpty()
        if (parentsA.isEmpty() || parentsB.isEmpty()) return false
        for (pA in parentsA) {
            val sibs = effectiveSiblings(pA)
            if (parentsB.any { it in sibs }) return true
        }
        return false
    }

    private fun isParentInLaw(parentInLaw: HeroId, childInLaw: HeroId): Boolean {
        for (spouse in spousesOf[childInLaw].orEmpty()) {
            if (parentInLaw in parentsOf[spouse].orEmpty()) return true
        }
        return false
    }

    private fun shareClan(a: HeroId, b: HeroId): Boolean {
        val clansA = clansOf[a] ?: return false
        val clansB = clansOf[b] ?: return false
        return clansA.any { it in clansB }
    }

    companion object {
        private const val MAX_VERTICAL_DEPTH = 3

        val EMPTY = KinshipGraph(
            parentsOf = emptyMap(),
            childrenOf = emptyMap(),
            siblingsOf = emptyMap(),
            spousesOf = emptyMap(),
            directBloodPairs = emptySet(),
            clansOf = emptyMap(),
        )

        fun build(
            heroes: Collection<HeroSnapshot> = emptyList(),
            persistedEdges: Collection<DirectedKinshipEdge> = emptyList(),
            relationships: Collection<Relationship> = emptyList(),
            persistedClans: Map<HeroId, Set<String>> = emptyMap(),
        ): KinshipGraph {
            val parentsOf = hashMapOf<HeroId, MutableSet<HeroId>>()
            val childrenOf = hashMapOf<HeroId, MutableSet<HeroId>>()
            val siblingsOf = hashMapOf<HeroId, MutableSet<HeroId>>()
            val spousesOf = hashMapOf<HeroId, MutableSet<HeroId>>()
            val directBloodPairs = hashSetOf<HeroPair>()
            val clansOf = hashMapOf<HeroId, MutableSet<String>>()

            fun addEdge(ownerId: HeroId, partnerId: HeroId, role: SpecialRelationType) {
                if (ownerId == partnerId) return
                when (role) {
                    SpecialRelationType.FATHER, SpecialRelationType.MOTHER -> {
                        parentsOf.getOrPut(ownerId) { hashSetOf() }.add(partnerId)
                        childrenOf.getOrPut(partnerId) { hashSetOf() }.add(ownerId)
                        directBloodPairs += HeroPair.of(ownerId, partnerId)
                    }

                    SpecialRelationType.CHILD -> {
                        childrenOf.getOrPut(ownerId) { hashSetOf() }.add(partnerId)
                        parentsOf.getOrPut(partnerId) { hashSetOf() }.add(ownerId)
                        directBloodPairs += HeroPair.of(ownerId, partnerId)
                    }

                    SpecialRelationType.BROTHER, SpecialRelationType.SISTER -> {
                        siblingsOf.getOrPut(ownerId) { hashSetOf() }.add(partnerId)
                        siblingsOf.getOrPut(partnerId) { hashSetOf() }.add(ownerId)
                        directBloodPairs += HeroPair.of(ownerId, partnerId)
                    }

                    SpecialRelationType.SPOUSE -> {
                        spousesOf.getOrPut(ownerId) { hashSetOf() }.add(partnerId)
                        spousesOf.getOrPut(partnerId) { hashSetOf() }.add(ownerId)
                    }

                    SpecialRelationType.SWORN_BOND,
                    SpecialRelationType.BELOVED,
                    SpecialRelationType.LOVER,
                    -> Unit
                }
            }

            for ((heroId, clans) in persistedClans) {
                if (clans.isNotEmpty()) {
                    clansOf.getOrPut(heroId) { hashSetOf() }.addAll(clans)
                }
            }

            for (edge in persistedEdges) {
                addEdge(edge.ownerId, edge.partnerId, edge.role)
            }

            for (hero in heroes) {
                hero.clanIds?.forEach { clan ->
                    if (clan.isNotBlank()) {
                        clansOf.getOrPut(hero.heroId) { hashSetOf() }.add(clan)
                    }
                }
                hero.nativeSocial?.specialRelations?.forEach { (partnerId, role) ->
                    addEdge(hero.heroId, partnerId, role)
                }
            }

            for (rel in relationships) {
                if (rel.isBloodRelative) {
                    directBloodPairs += rel.pair
                } else if (rel.specialRole == SpecialRelationType.SPOUSE) {
                    addEdge(rel.pair.heroA, rel.pair.heroB, SpecialRelationType.SPOUSE)
                }
            }

            if (parentsOf.isEmpty() && childrenOf.isEmpty() && siblingsOf.isEmpty() &&
                spousesOf.isEmpty() && directBloodPairs.isEmpty() && clansOf.isEmpty()
            ) {
                return EMPTY
            }

            return KinshipGraph(
                parentsOf = parentsOf,
                childrenOf = childrenOf,
                siblingsOf = siblingsOf,
                spousesOf = spousesOf,
                directBloodPairs = directBloodPairs,
                clansOf = clansOf,
            )
        }
    }
}
