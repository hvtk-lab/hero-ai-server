package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
import io.github.hvtklab.heroai.server.domain.social.FamilyKinshipResolver
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipExplanation
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipKind
import io.github.hvtklab.heroai.server.domain.social.model.FamilyQuarantineReason
import io.github.hvtklab.heroai.server.domain.social.model.ParentalRole
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceEdgeEntity

/** Outcome of the biological family and conflict check for a proposal or pending reply. */
enum class ProposalFamilyDecision {
    ALLOWED,
    BLOCKED_CONFIRMED_KINSHIP,
    DEFERRED_RELEVANT_DISPUTE,
}

/** Auditable verdict for one `(heroA, heroB, action)` evaluation at a campaign cutoff. */
data class ProposalFamilyCheck(
    val decision: ProposalFamilyDecision,
    val action: ProposalKind,
    val confirmedKinds: Set<FamilyKinshipKind> = emptySet(),
    val sources: Set<FamilyEvidenceSource> = emptySet(),
    val reason: String,
    val explanation: FamilyKinshipExplanation? = null,
    val verification: VanillaVerificationResult? = null,
) {
    val isAllowed: Boolean
        get() = decision == ProposalFamilyDecision.ALLOWED
}

/**
 * Snapshot-scoped prepared family evidence graph reused across all pair checks in one tick or batch
 * to avoid per-pair database queries or repeated graph construction.
 */
class PreparedFamilyEvidence private constructor(
    val campaignKey: String,
    val cutoffDay: Int,
    val verification: VanillaVerificationResult?,
    private val effectiveEdges: List<FamilyEvidenceEdgeEntity>,
    private val coverage: List<FamilyEvidenceCoverageEntity>,
    private val cleanParentEdges: Set<DirectedParentEdge>,
    private val cleanParentsByChild: Map<String, Set<String>>,
    private val cleanChildrenByParent: Map<String, Set<String>>,
    private val cleanSiblingPairs: Set<Pair<String, String>>,
    private val nonSelfParentClaims: List<ParentEdgeClaim>,
    private val nonSelfSiblingClaims: List<SiblingEdgeClaim>,
) {
    internal data class DirectedParentEdge(val childId: String, val parentId: String, val role: ParentalRole)
    internal data class ParentEdgeClaim(val childId: String, val parentId: String, val role: ParentalRole)
    internal data class SiblingEdgeClaim(val leftId: String, val rightId: String)

    /** Resolves confirmed `#66` paths plus curated ancestry (when verified) for [heroAId] and [heroBId]. */
    fun explain(heroAId: String, heroBId: String): FamilyKinshipExplanation =
        FamilyKinshipResolver.resolve(campaignKey, heroAId, heroBId, cutoffDay, effectiveEdges, coverage)

    /**
     * Checks whether [action] between [heroAId] and [heroBId] is allowed, blocked by a confirmed `#66` path
     * (or direct blood role), or deferred by a consistent disputed path within 2 hops of either hero.
     */
    fun check(
        heroAId: HeroId,
        heroBId: HeroId,
        action: ProposalKind,
        directBloodRelative: Boolean = false,
    ): ProposalFamilyCheck {
        if (heroAId == heroBId) {
            return ProposalFamilyCheck(
                decision = ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP,
                action = action,
                reason = "same_hero",
                verification = verification,
            )
        }

        val explanation = explain(heroAId.value, heroBId.value)
        if (explanation.supportedPaths.isNotEmpty()) {
            val kinds = explanation.supportedPaths.mapTo(linkedSetOf()) { it.kind }
            val sources = explanation.supportedPaths
                .flatMap { path -> path.steps.flatMap { it.evidence } + path.classificationEvidence }
                .mapTo(linkedSetOf()) { it.source }
            return ProposalFamilyCheck(
                decision = ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP,
                action = action,
                confirmedKinds = kinds,
                sources = sources,
                reason = "confirmed_kinship:${kinds.joinToString(",") { it.name }}",
                explanation = explanation,
                verification = verification,
            )
        }

        if (directBloodRelative) {
            return ProposalFamilyCheck(
                decision = ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP,
                action = action,
                sources = setOf(FamilyEvidenceSource.LIVE),
                reason = "direct_blood_role",
                explanation = explanation,
                verification = verification,
            )
        }

        val hasActionableDispute = explanation.quarantinedClaims.any {
            FamilyQuarantineReason.SELF_PARENTAGE !in it.reasons &&
                FamilyQuarantineReason.SELF_SIBLING !in it.reasons &&
                FamilyQuarantineReason.DISJOINT_SIBLING_PARENTS !in it.reasons
        }
        if (hasActionableDispute) {
            val disputeSources = explanation.quarantinedClaims
                .filter {
                    FamilyQuarantineReason.SELF_PARENTAGE !in it.reasons &&
                        FamilyQuarantineReason.SELF_SIBLING !in it.reasons &&
                        FamilyQuarantineReason.DISJOINT_SIBLING_PARENTS !in it.reasons
                }
                .mapTo(linkedSetOf()) { it.source }
            val disputeKind = findConsistentDisputedPath(heroAId.value, heroBId.value, explanation)
            if (disputeKind != null) {
                return ProposalFamilyCheck(
                    decision = ProposalFamilyDecision.DEFERRED_RELEVANT_DISPUTE,
                    action = action,
                    sources = disputeSources,
                    reason = "disputed_kinship:${disputeKind.name}",
                    explanation = explanation,
                    verification = verification,
                )
            }
        }

        return ProposalFamilyCheck(
            decision = ProposalFamilyDecision.ALLOWED,
            action = action,
            reason = "clear",
            explanation = explanation,
            verification = verification,
        )
    }

    /**
     * Bounded 2-hop consistent dispute-impact search matching `#66`'s max depth (grandparent / first cousin).
     *
     * Returns the first `#66` [FamilyKinshipKind] completable by a consistent subset of candidate edges
     * (at most 1 father, 1 mother, and 2 distinct parents per hero; acyclic; no disjoint-sibling contradiction)
     * that uses at least one disputed edge, or `null` when no credible dispute can relate the pair.
     */
    private fun findConsistentDisputedPath(
        heroA: String,
        heroB: String,
        explanation: FamilyKinshipExplanation,
    ): FamilyKinshipKind? {
        val withinTwoHops = computeTwoHopNeighborhood(heroA, heroB)

        val disjointSiblingPairs = explanation.quarantinedClaims
            .filter { FamilyQuarantineReason.DISJOINT_SIBLING_PARENTS in it.reasons }
            .mapTo(hashSetOf()) { canonicalPair(it.ownerId, it.targetId) }

        val candidateParentEdges = linkedSetOf<ParentEdgeClaim>()
        for (claim in nonSelfParentClaims) {
            if (claim.childId in withinTwoHops && claim.parentId in withinTwoHops) {
                candidateParentEdges += claim
            }
        }
        val candidateSiblingPairs = linkedSetOf<Pair<String, String>>()
        for (claim in nonSelfSiblingClaims) {
            val pair = canonicalPair(claim.leftId, claim.rightId)
            if (pair in disjointSiblingPairs) continue
            if (pair.first in withinTwoHops && pair.second in withinTwoHops) {
                candidateSiblingPairs += pair
            }
        }

        // Index clean edges (confirmed) vs disputed edges (quarantined but eligible individually).
        val cleanParentPairs = cleanParentEdges.mapTo(hashSetOf()) { it.childId to it.parentId }
        val parentsOf = candidateParentEdges.groupBy { it.childId }
        val childrenOf = candidateParentEdges.groupBy { it.parentId }
        val siblingsOf = linkedMapOf<String, MutableSet<String>>()
        for (pair in candidateSiblingPairs) {
            siblingsOf.getOrPut(pair.first) { linkedSetOf() }.add(pair.second)
            siblingsOf.getOrPut(pair.second) { linkedSetOf() }.add(pair.first)
        }

        fun isDisputedParent(e: ParentEdgeClaim): Boolean = (e.childId to e.parentId) !in cleanParentPairs
        fun isDisputedSibling(u: String, v: String): Boolean = canonicalPair(u, v) !in cleanSiblingPairs

        fun isConsistent(
            chosenParents: List<ParentEdgeClaim>,
            chosenSiblings: List<Pair<String, String>>,
        ): Boolean {
            // Check per-child role/count caps over (cleanParentEdges ∪ chosenParents).
            val fathers = hashMapOf<String, MutableSet<String>>()
            val mothers = hashMapOf<String, MutableSet<String>>()
            val allParents = hashMapOf<String, MutableSet<String>>()
            val parentAdj = hashMapOf<String, MutableSet<String>>()

            fun addParent(childId: String, parentId: String, role: ParentalRole): Boolean {
                if (childId == parentId) return false
                val f = fathers.getOrPut(childId) { hashSetOf() }
                val m = mothers.getOrPut(childId) { hashSetOf() }
                val p = allParents.getOrPut(childId) { hashSetOf() }
                when (role) {
                    ParentalRole.FATHER -> {
                        if (parentId in m) return false
                        f += parentId
                        if (f.size > 1) return false
                    }
                    ParentalRole.MOTHER -> {
                        if (parentId in f) return false
                        m += parentId
                        if (m.size > 1) return false
                    }
                    ParentalRole.UNSPECIFIED -> Unit
                }
                p += parentId
                if (p.size > 2) return false
                parentAdj.getOrPut(childId) { hashSetOf() }.add(parentId)
                return true
            }

            // Start from clean edges; if a chosen disputed edge re-specifies the same (child, parent), refine its role.
            val cleanRoleMap = cleanParentEdges.associate { (it.childId to it.parentId) to it.role }
            for (edge in cleanParentEdges) {
                if (!addParent(edge.childId, edge.parentId, edge.role)) return false
            }
            for (edge in chosenParents) {
                val existingClean = cleanRoleMap[edge.childId to edge.parentId]
                if (existingClean != null && existingClean != ParentalRole.UNSPECIFIED &&
                    edge.role != ParentalRole.UNSPECIFIED && existingClean != edge.role
                ) {
                    return false
                }
                if (!addParent(edge.childId, edge.parentId, edge.role)) return false
            }

            // Acyclicity check on (cleanParentEdges ∪ chosenParents).
            val color = hashMapOf<String, Int>()
            fun hasCycle(node: String): Boolean {
                color[node] = 1
                for (next in parentAdj[node].orEmpty()) {
                    when (color[next] ?: 0) {
                        1 -> return true
                        0 -> if (hasCycle(next)) return true
                    }
                }
                color[node] = 2
                return false
            }
            for (node in parentAdj.keys) {
                if ((color[node] ?: 0) == 0 && hasCycle(node)) return false
            }

            // Check explicit sibling edges are not disproved by two complete disjoint parent sets.
            for ((u, v) in chosenSiblings) {
                val pu = allParents[u].orEmpty()
                val pv = allParents[v].orEmpty()
                if (pu.size == 2 && pv.size == 2 && pu.none { it in pv }) return false
            }
            return true
        }

        // Order endpoints canonically so (heroA, heroB) and (heroB, heroA) evaluate identically.
        val (first, second) = if (heroA <= heroB) heroA to heroB else heroB to heroA

        // 1. Direct PARENT / CHILD (1 hop)
        for (e in parentsOf[first].orEmpty()) {
            if (e.parentId == second && isDisputedParent(e) && isConsistent(listOf(e), emptyList())) {
                return FamilyKinshipKind.PARENT
            }
        }
        for (e in childrenOf[first].orEmpty()) {
            if (e.childId == second && isDisputedParent(e) && isConsistent(listOf(e), emptyList())) {
                return FamilyKinshipKind.CHILD
            }
        }

        // 2. Explicit SIBLING (1 hop)
        if (second in siblingsOf[first].orEmpty() && isDisputedSibling(first, second)) {
            if (isConsistent(emptyList(), listOf(canonicalPair(first, second)))) {
                return FamilyKinshipKind.SIBLING
            }
        }

        // 3. Derived SIBLING via shared parent (2 hops)
        for (eA in parentsOf[first].orEmpty()) {
            if (eA.parentId == second) continue
            for (eB in parentsOf[second].orEmpty()) {
                if (eB.parentId != eA.parentId) continue
                if (!isDisputedParent(eA) && !isDisputedParent(eB)) continue
                if (isConsistent(listOf(eA, eB), emptyList())) return FamilyKinshipKind.SIBLING
            }
        }

        // 4. GRANDPARENT / GRANDCHILD (2 hops)
        for (e1 in parentsOf[first].orEmpty()) {
            if (e1.parentId == second) continue
            for (e2 in parentsOf[e1.parentId].orEmpty()) {
                if (e2.parentId != second) continue
                if (!isDisputedParent(e1) && !isDisputedParent(e2)) continue
                if (isConsistent(listOf(e1, e2), emptyList())) return FamilyKinshipKind.GRANDPARENT
            }
        }
        for (e1 in childrenOf[first].orEmpty()) {
            if (e1.childId == second) continue
            for (e2 in childrenOf[e1.childId].orEmpty()) {
                if (e2.childId != second) continue
                if (!isDisputedParent(e1) && !isDisputedParent(e2)) continue
                if (isConsistent(listOf(e1, e2), emptyList())) return FamilyKinshipKind.GRANDCHILD
            }
        }

        // 5. PARENT_SIBLING (parent of first is sibling of second)
        for (eAP in parentsOf[first].orEmpty()) {
            val p = eAP.parentId
            if (p == second) continue
            if (second in siblingsOf[p].orEmpty()) {
                if ((isDisputedParent(eAP) || isDisputedSibling(p, second)) &&
                    isConsistent(listOf(eAP), listOf(canonicalPair(p, second)))
                ) {
                    return FamilyKinshipKind.PARENT_SIBLING
                }
            }
            for (ePG in parentsOf[p].orEmpty()) {
                val gp = ePG.parentId
                if (gp == first || gp == second || gp == p) continue
                for (eBG in parentsOf[second].orEmpty()) {
                    if (eBG.parentId != gp) continue
                    if (!isDisputedParent(eAP) && !isDisputedParent(ePG) && !isDisputedParent(eBG)) continue
                    if (isConsistent(listOf(eAP, ePG, eBG), emptyList())) return FamilyKinshipKind.PARENT_SIBLING
                }
            }
        }

        // 6. SIBLING_CHILD (first is sibling of parent of second)
        for (eBP in parentsOf[second].orEmpty()) {
            val p = eBP.parentId
            if (p == first) continue
            if (p in siblingsOf[first].orEmpty()) {
                if ((isDisputedParent(eBP) || isDisputedSibling(first, p)) &&
                    isConsistent(listOf(eBP), listOf(canonicalPair(first, p)))
                ) {
                    return FamilyKinshipKind.SIBLING_CHILD
                }
            }
            for (ePG in parentsOf[p].orEmpty()) {
                val gp = ePG.parentId
                if (gp == first || gp == second || gp == p) continue
                for (eAG in parentsOf[first].orEmpty()) {
                    if (eAG.parentId != gp) continue
                    if (!isDisputedParent(eBP) && !isDisputedParent(ePG) && !isDisputedParent(eAG)) continue
                    if (isConsistent(listOf(eBP, ePG, eAG), emptyList())) return FamilyKinshipKind.SIBLING_CHILD
                }
            }
        }

        // 7. FIRST_COUSIN (distinct parents of first and second are siblings)
        for (eAP in parentsOf[first].orEmpty()) {
            val pA = eAP.parentId
            if (pA == second) continue
            for (eBP in parentsOf[second].orEmpty()) {
                val pB = eBP.parentId
                if (pB == first || pB == pA) continue
                if (pB in siblingsOf[pA].orEmpty()) {
                    if ((isDisputedParent(eAP) || isDisputedParent(eBP) || isDisputedSibling(pA, pB)) &&
                        isConsistent(listOf(eAP, eBP), listOf(canonicalPair(pA, pB)))
                    ) {
                        return FamilyKinshipKind.FIRST_COUSIN
                    }
                }
                for (eAG in parentsOf[pA].orEmpty()) {
                    val gp = eAG.parentId
                    if (gp == first || gp == second || gp == pA || gp == pB) continue
                    for (eBG in parentsOf[pB].orEmpty()) {
                        if (eBG.parentId != gp) continue
                        if (!isDisputedParent(eAP) && !isDisputedParent(eBP) &&
                            !isDisputedParent(eAG) && !isDisputedParent(eBG)
                        ) continue
                        if (isConsistent(listOf(eAP, eBP, eAG, eBG), emptyList())) {
                            return FamilyKinshipKind.FIRST_COUSIN
                        }
                    }
                }
            }
        }

        return null
    }

    private fun computeTwoHopNeighborhood(heroA: String, heroB: String): Set<String> {
        val adj = hashMapOf<String, MutableSet<String>>()
        for (c in nonSelfParentClaims) {
            adj.getOrPut(c.childId) { hashSetOf() }.add(c.parentId)
            adj.getOrPut(c.parentId) { hashSetOf() }.add(c.childId)
        }
        for (s in nonSelfSiblingClaims) {
            adj.getOrPut(s.leftId) { hashSetOf() }.add(s.rightId)
            adj.getOrPut(s.rightId) { hashSetOf() }.add(s.leftId)
        }
        val reached = hashSetOf<String>()
        for (seed in listOf(heroA, heroB)) {
            reached += seed
            var frontier = setOf(seed)
            repeat(MAX_DISPUTE_HOPS) {
                val next = hashSetOf<String>()
                for (u in frontier) {
                    for (v in adj[u].orEmpty()) {
                        if (reached.add(v)) next += v
                    }
                }
                frontier = next
            }
        }
        return reached
    }

    companion object {
        const val MAX_DISPUTE_HOPS = 2

        private fun canonicalPair(a: String, b: String): Pair<String, String> =
            if (a <= b) a to b else b to a

        /**
         * Prepares native family evidence at [cutoffDay] and merges verified `cao-v1` curated edges on read
         * when [scenarioId] and native `SCENARIO` Cao anchors pass [VanillaCampaignVerifier.verify].
         */
        fun prepare(
            campaignKey: String,
            cutoffDay: Int,
            edges: List<FamilyEvidenceEdgeEntity>,
            coverage: List<FamilyEvidenceCoverageEntity> = emptyList(),
            scenarioId: String? = null,
            organizationEdges: List<OrganizationEvidenceEdgeEntity> = emptyList(),
            organizationCoverage: List<OrganizationEvidenceCoverageEntity> = emptyList(),
            scenarioProfile: NativeScenarioProfileSnapshot? = null,
        ): PreparedFamilyEvidence {
            val nativeActive = edges.filter {
                it.campaignKey == campaignKey &&
                    !it.isReverted &&
                    it.observedDay <= cutoffDay &&
                    (it.endedDay == null || it.endedDay > cutoffDay)
            }
            val verification = scenarioId?.let {
                VanillaCampaignVerifier.verify(
                    campaignKey = campaignKey,
                    scenarioId = it,
                    cutoffDay = cutoffDay,
                    familyEdges = nativeActive,
                    organizationEdges = organizationEdges,
                    organizationCoverage = organizationCoverage,
                    scenarioProfile = scenarioProfile,
                )
            }
            val curatedEdges = if (verification?.verified == true && verification.catalogue != null) {
                verification.catalogue.toReadOnlyEdges(campaignKey)
            } else {
                emptyList()
            }
            val combined = if (curatedEdges.isEmpty()) nativeActive else nativeActive + curatedEdges

            val nonSelfParentClaims = linkedSetOf<ParentEdgeClaim>()
            val nonSelfSiblingClaims = linkedSetOf<SiblingEdgeClaim>()
            for (edge in combined) {
                if (edge.ownerId == edge.targetId) continue
                when (edge.role) {
                    FamilyEdgeRole.FATHER -> nonSelfParentClaims += ParentEdgeClaim(edge.ownerId, edge.targetId, ParentalRole.FATHER)
                    FamilyEdgeRole.MOTHER -> nonSelfParentClaims += ParentEdgeClaim(edge.ownerId, edge.targetId, ParentalRole.MOTHER)
                    FamilyEdgeRole.CHILD -> nonSelfParentClaims += ParentEdgeClaim(edge.targetId, edge.ownerId, ParentalRole.UNSPECIFIED)
                    FamilyEdgeRole.BROTHER,
                    FamilyEdgeRole.SISTER,
                    FamilyEdgeRole.SIBLING,
                    -> {
                        val (l, r) = canonicalPair(edge.ownerId, edge.targetId)
                        nonSelfSiblingClaims += SiblingEdgeClaim(l, r)
                    }
                    FamilyEdgeRole.UNKNOWN -> Unit
                }
            }

            // Mirror FamilyKinshipResolver's clean-edge classification once per snapshot.
            val cleanResult = computeCleanGraph(nonSelfParentClaims.toList(), nonSelfSiblingClaims.toList())

            return PreparedFamilyEvidence(
                campaignKey = campaignKey,
                cutoffDay = cutoffDay,
                verification = verification,
                effectiveEdges = combined,
                coverage = coverage,
                cleanParentEdges = cleanResult.cleanParents,
                cleanParentsByChild = cleanResult.parentsByChild,
                cleanChildrenByParent = cleanResult.childrenByParent,
                cleanSiblingPairs = cleanResult.cleanSiblings,
                nonSelfParentClaims = nonSelfParentClaims.toList(),
                nonSelfSiblingClaims = nonSelfSiblingClaims.toList(),
            )
        }

        private data class CleanGraph(
            val cleanParents: Set<DirectedParentEdge>,
            val parentsByChild: Map<String, Set<String>>,
            val childrenByParent: Map<String, Set<String>>,
            val cleanSiblings: Set<Pair<String, String>>,
        )

        private fun computeCleanGraph(
            parentClaims: List<ParentEdgeClaim>,
            siblingClaims: List<SiblingEdgeClaim>,
        ): CleanGraph {
            val quarantinedParent = hashSetOf<ParentEdgeClaim>()
            val byChild = parentClaims.groupBy { it.childId }
            for ((_, claims) in byChild) {
                for ((_, pairClaims) in claims.groupBy { it.parentId }) {
                    val roles = pairClaims.map { it.role }.toSet()
                    if (ParentalRole.FATHER in roles && ParentalRole.MOTHER in roles) {
                        quarantinedParent += pairClaims
                    }
                }
                val fatherIds = claims.filter { it.role == ParentalRole.FATHER }.map { it.parentId }.toSet()
                if (fatherIds.size > 1) {
                    quarantinedParent += claims.filter { it.parentId in fatherIds }
                }
                val motherIds = claims.filter { it.role == ParentalRole.MOTHER }.map { it.parentId }.toSet()
                if (motherIds.size > 1) {
                    quarantinedParent += claims.filter { it.parentId in motherIds }
                }
                val remaining = claims.filter { it !in quarantinedParent }
                if (remaining.map { it.parentId }.toSet().size > 2) {
                    quarantinedParent += remaining
                }
            }

            // Tarjan SCC on remaining claims.
            val acyclicCandidates = parentClaims.filter { it !in quarantinedParent }
            val adj = hashMapOf<String, MutableSet<String>>()
            val nodes = linkedSetOf<String>()
            for (c in acyclicCandidates) {
                nodes += c.childId
                nodes += c.parentId
                adj.getOrPut(c.childId) { linkedSetOf() }.add(c.parentId)
            }
            var nextIdx = 0
            val idx = hashMapOf<String, Int>()
            val low = hashMapOf<String, Int>()
            val onStack = hashSetOf<String>()
            val stack = ArrayDeque<String>()
            val compOf = hashMapOf<String, Int>()
            val compSize = hashMapOf<Int, Int>()
            var nextComp = 0
            fun scc(u: String) {
                idx[u] = nextIdx
                low[u] = nextIdx
                nextIdx++
                stack.addLast(u)
                onStack += u
                for (v in adj[u].orEmpty().sorted()) {
                    if (v !in idx) {
                        scc(v)
                        low[u] = minOf(low.getValue(u), low.getValue(v))
                    } else if (v in onStack) {
                        low[u] = minOf(low.getValue(u), idx.getValue(v))
                    }
                }
                if (low[u] == idx[u]) {
                    val cid = nextComp++
                    var count = 0
                    while (true) {
                        val m = stack.removeLast()
                        onStack -= m
                        compOf[m] = cid
                        count++
                        if (m == u) break
                    }
                    compSize[cid] = count
                }
            }
            for (n in nodes.sorted()) {
                if (n !in idx) scc(n)
            }
            for (c in acyclicCandidates) {
                val cid = compOf[c.childId]
                if (cid != null && cid == compOf[c.parentId] && (compSize[cid] ?: 0) > 1) {
                    quarantinedParent += c
                }
            }

            val cleanEdges = linkedSetOf<DirectedParentEdge>()
            val parentsByChild = linkedMapOf<String, MutableSet<String>>()
            val childrenByParent = linkedMapOf<String, MutableSet<String>>()
            for ((pair, claims) in parentClaims.filter { it !in quarantinedParent }.groupBy { it.childId to it.parentId }) {
                val role = when {
                    claims.any { it.role == ParentalRole.FATHER } -> ParentalRole.FATHER
                    claims.any { it.role == ParentalRole.MOTHER } -> ParentalRole.MOTHER
                    else -> ParentalRole.UNSPECIFIED
                }
                cleanEdges += DirectedParentEdge(pair.first, pair.second, role)
                parentsByChild.getOrPut(pair.first) { linkedSetOf() }.add(pair.second)
                childrenByParent.getOrPut(pair.second) { linkedSetOf() }.add(pair.first)
            }

            val cleanSiblings = linkedSetOf<Pair<String, String>>()
            for (sib in siblingClaims) {
                val left = parentsByChild[sib.leftId].orEmpty()
                val right = parentsByChild[sib.rightId].orEmpty()
                if (left.size == 2 && right.size == 2 && left.none { it in right }) continue
                cleanSiblings += canonicalPair(sib.leftId, sib.rightId)
            }

            return CleanGraph(cleanEdges, parentsByChild, childrenByParent, cleanSiblings)
        }
    }
}

/**
 * Pure proposal eligibility policy for `#68`.
 *
 * Applies biological kinship checks and pair-specific dispute deferral separately to confession, marriage,
 * and sworn oaths. A shared clan, surname, roster, service role, or faction alone never blocks an action.
 */
object ProposalEligibility {
    fun check(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        action: ProposalKind,
        specialRole: SpecialRelationType?,
        familyEvidence: PreparedFamilyEvidence? = null,
    ): ProposalFamilyCheck {
        val directBlood = MilestoneEligibility.areBloodRelatives(heroA, heroB, specialRole)
        if (familyEvidence == null) {
            return if (directBlood) {
                ProposalFamilyCheck(
                    decision = ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP,
                    action = action,
                    sources = setOf(FamilyEvidenceSource.LIVE),
                    reason = "direct_blood_role",
                )
            } else {
                ProposalFamilyCheck(
                    decision = ProposalFamilyDecision.ALLOWED,
                    action = action,
                    reason = "clear",
                )
            }
        }
        return familyEvidence.check(heroA.heroId, heroB.heroId, action, directBlood)
    }

    fun checkByIds(
        heroAId: HeroId,
        heroBId: HeroId,
        action: ProposalKind,
        directBloodRelative: Boolean,
        familyEvidence: PreparedFamilyEvidence?,
    ): ProposalFamilyCheck {
        if (familyEvidence == null) {
            return if (directBloodRelative) {
                ProposalFamilyCheck(
                    decision = ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP,
                    action = action,
                    sources = setOf(FamilyEvidenceSource.LIVE),
                    reason = "direct_blood_role",
                )
            } else {
                ProposalFamilyCheck(
                    decision = ProposalFamilyDecision.ALLOWED,
                    action = action,
                    reason = "clear",
                )
            }
        }
        return familyEvidence.check(heroAId, heroBId, action, directBloodRelative)
    }

    /** True if any of the three proposal actions is blocked or deferred for this pair (e.g., cooldown skipping). */
    fun isBlockedOrDeferred(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        specialRole: SpecialRelationType?,
        familyEvidence: PreparedFamilyEvidence?,
    ): Boolean = !check(heroA, heroB, ProposalKind.CONFESS, specialRole, familyEvidence).isAllowed
}
