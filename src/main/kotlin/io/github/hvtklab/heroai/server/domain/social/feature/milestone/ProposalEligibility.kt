package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
import io.github.hvtklab.heroai.server.domain.social.FamilyKinshipResolver
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipExplanation
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipKind
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipPath
import io.github.hvtklab.heroai.server.domain.social.model.FamilyPathStepRelation
import io.github.hvtklab.heroai.server.domain.social.model.FamilyQuarantineReason
import io.github.hvtklab.heroai.server.domain.social.model.HeroIdentityResolver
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
 * Snapshot-scoped prepared family evidence reusing one shared [FamilyKinshipResolver.PreparedFamilyGraph]
 * across all pair and action checks in a tick or batch (F3 — zero repeated conflict classification).
 */
class PreparedFamilyEvidence private constructor(
    val campaignKey: String,
    val cutoffDay: Int,
    val verification: VanillaVerificationResult?,
    internal val graph: FamilyKinshipResolver.PreparedFamilyGraph,
    val identities: HeroIdentityResolver = HeroIdentityResolver.EMPTY,
    private val rawEdgesForUnaliasedCheck: List<FamilyEvidenceEdgeEntity> = emptyList(),
    private val rawCoverageForUnaliasedCheck: List<FamilyEvidenceCoverageEntity> = emptyList(),
) {
    /** Number of distinct unordered pairs evaluated against [graph] (exposed for regression checks). */
    var resolvedPairCount: Int = 0
        private set

    private val pairDecisionCache = hashMapOf<Pair<String, String>, PairVerdict>()

    /**
     * Lazy unaliased graph built only when aliases exist with unconfirmed coverage (`UNAVAILABLE`)
     * and a write path needs to verify whether a prohibited kinship path holds independently of aliases (M2 F1 R2).
     */
    private val unaliasedGraph: FamilyKinshipResolver.PreparedFamilyGraph? by lazy(LazyThreadSafetyMode.NONE) {
        if (rawEdgesForUnaliasedCheck.isEmpty()) null
        else FamilyKinshipResolver.prepare(campaignKey, cutoffDay, rawEdgesForUnaliasedCheck, rawCoverageForUnaliasedCheck)
    }

    private data class PairVerdict(
        val decision: ProposalFamilyDecision,
        val confirmedKinds: Set<FamilyKinshipKind>,
        val sources: Set<FamilyEvidenceSource>,
        val reason: String,
        val explanation: FamilyKinshipExplanation,
    )

    /** Resolves confirmed `#66` paths plus curated ancestry (when verified) using the prepared [graph]. */
    fun explain(heroAId: String, heroBId: String): FamilyKinshipExplanation =
        graph.resolve(identities.canonicalId(heroAId), identities.canonicalId(heroBId))

    /** Confirmed paths that trigger proposal/reconciliation restrictions (agnatic-only for first cousins once removed). */
    fun prohibitedPaths(heroAId: String, heroBId: String): List<FamilyKinshipPath> =
        explain(heroAId, heroBId).supportedPaths.filter(::isProhibitedPath)

    /**
     * Prohibited paths authorized for mutating writes / native repair commands (M2 F1 R2).
     *
     * Defers any path that depends on an unconfirmed/stale alias (including intermediate nodes)
     * while preserving independent unaliased kinship paths.
     */
    fun prohibitedPathsForWrite(heroAId: String, heroBId: String): List<FamilyKinshipPath> {
        if (identities.isQuarantined(heroAId) || identities.isQuarantined(heroBId)) return emptyList()
        val aliased = prohibitedPaths(heroAId, heroBId)
        if (aliased.isEmpty() || identities.isWriteConfirmed) return aliased
        return unaliasedGraph?.resolve(heroAId, heroBId)?.supportedPaths?.filter(::isProhibitedPath).orEmpty()
    }

    /** True if a confirmed prohibited kinship path connects the pair. */
    fun hasConfirmedKinship(heroAId: String, heroBId: String): Boolean =
        prohibitedPaths(heroAId, heroBId).isNotEmpty()

    /** True if a confirmed prohibited kinship path authorized for write operations connects the pair. */
    fun hasConfirmedWriteKinship(heroAId: String, heroBId: String): Boolean =
        prohibitedPathsForWrite(heroAId, heroBId).isNotEmpty()

    internal fun hasConfirmedKinship(explanation: FamilyKinshipExplanation): Boolean =
        explanation.supportedPaths.any(::isProhibitedPath)

    /** Checks shared-child evidence across all family evidence edges (including deceased/off-roster/generated). */
    fun sharedChildStatus(heroAId: String, heroBId: String): FamilyKinshipResolver.PreparedFamilyGraph.SharedChildResult =
        graph.sharedChildStatus(identities.canonicalId(heroAId), identities.canonicalId(heroBId))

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
        if (identities.isQuarantined(heroAId.value) || identities.isQuarantined(heroBId.value)) {
            return ProposalFamilyCheck(
                decision = ProposalFamilyDecision.DEFERRED_RELEVANT_DISPUTE,
                action = action,
                reason = "quarantined_identity",
                verification = verification,
            )
        }
        val canonicalA = identities.canonicalId(heroAId.value)
        val canonicalB = identities.canonicalId(heroBId.value)
        if (canonicalA == canonicalB) {
            return ProposalFamilyCheck(
                decision = ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP,
                action = action,
                reason = "same_hero",
                verification = verification,
            )
        }

        val canonical = canonicalPair(canonicalA, canonicalB)
        val verdict = pairDecisionCache.getOrPut(canonical) {
            resolvedPairCount++
            evaluatePair(canonical.first, canonical.second)
        }

        if (verdict.decision == ProposalFamilyDecision.ALLOWED && directBloodRelative) {
            return ProposalFamilyCheck(
                decision = ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP,
                action = action,
                sources = setOf(FamilyEvidenceSource.LIVE),
                reason = "direct_blood_role",
                explanation = verdict.explanation,
                verification = verification,
            )
        }

        return ProposalFamilyCheck(
            decision = verdict.decision,
            action = action,
            confirmedKinds = verdict.confirmedKinds,
            sources = verdict.sources,
            reason = verdict.reason,
            explanation = verdict.explanation,
            verification = verification,
        )
    }

    private fun evaluatePair(first: String, second: String): PairVerdict {
        val explanation = graph.resolve(first, second)
        val prohibited = explanation.supportedPaths.filter(::isProhibitedPath)
        if (prohibited.isNotEmpty()) {
            val kinds = prohibited.mapTo(linkedSetOf()) { it.kind }
            val sources = prohibited
                .flatMap { path -> path.steps.flatMap { it.evidence } + path.classificationEvidence }
                .mapTo(linkedSetOf()) { it.source }
            return PairVerdict(
                decision = ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP,
                confirmedKinds = kinds,
                sources = sources,
                reason = "confirmed_kinship:${kinds.joinToString(",") { it.name }}",
                explanation = explanation,
            )
        }

        val actionableDisputes = explanation.quarantinedClaims.filter {
            FamilyQuarantineReason.SELF_PARENTAGE !in it.reasons &&
                FamilyQuarantineReason.SELF_SIBLING !in it.reasons &&
                FamilyQuarantineReason.DISJOINT_SIBLING_PARENTS !in it.reasons
        }
        if (actionableDisputes.isNotEmpty()) {
            val disputeSources = actionableDisputes.mapTo(linkedSetOf()) { it.source }
            val disputeKind = findConsistentDisputedPath(first, second, explanation)
            if (disputeKind != null) {
                return PairVerdict(
                    decision = ProposalFamilyDecision.DEFERRED_RELEVANT_DISPUTE,
                    confirmedKinds = emptySet(),
                    sources = disputeSources,
                    reason = "disputed_kinship:${disputeKind.name}",
                    explanation = explanation,
                )
            }
        }

        return PairVerdict(
            decision = ProposalFamilyDecision.ALLOWED,
            confirmedKinds = emptySet(),
            sources = emptySet(),
            reason = "clear",
            explanation = explanation,
        )
    }

    /**
     * Bounded 2-hop consistent dispute-impact search matching `#66`'s max depth (grandparent / first cousin).
     */
    private fun findConsistentDisputedPath(
        first: String,
        second: String,
        explanation: FamilyKinshipExplanation,
    ): FamilyKinshipKind? {
        val withinHops = graph.twoHopNeighborhood(first, second, MAX_DISPUTE_HOPS)

        val disjointSiblingPairs = explanation.quarantinedClaims
            .filter { FamilyQuarantineReason.DISJOINT_SIBLING_PARENTS in it.reasons }
            .mapTo(hashSetOf()) { canonicalPair(it.ownerId, it.targetId) }

        val candidateParentEdges = graph.nonSelfParentClaims.filter {
            it.childId in withinHops && it.parentId in withinHops
        }
        val candidateSiblingPairs = graph.nonSelfSiblingPairs.filter { pair ->
            pair !in disjointSiblingPairs && pair.first in withinHops && pair.second in withinHops
        }

        val cleanParentEdges = graph.cleanParentLinks
        val cleanParentPairs = cleanParentEdges.mapTo(hashSetOf()) { it.childId to it.parentId }
        val cleanRoleMap = cleanParentEdges.associate { (it.childId to it.parentId) to it.role }
        val cleanSiblingPairs = graph.cleanSiblingPairs

        val parentsOf = candidateParentEdges.groupBy { it.childId }
        val childrenOf = candidateParentEdges.groupBy { it.parentId }
        val siblingsOf = linkedMapOf<String, MutableSet<String>>()
        for (pair in candidateSiblingPairs) {
            siblingsOf.getOrPut(pair.first) { linkedSetOf() }.add(pair.second)
            siblingsOf.getOrPut(pair.second) { linkedSetOf() }.add(pair.first)
        }

        fun isDisputedParent(e: FamilyKinshipResolver.PreparedFamilyGraph.RawParentLink): Boolean =
            (e.childId to e.parentId) !in cleanParentPairs

        fun isDisputedSibling(u: String, v: String): Boolean =
            canonicalPair(u, v) !in cleanSiblingPairs

        fun isConsistent(
            chosenParents: List<FamilyKinshipResolver.PreparedFamilyGraph.RawParentLink>,
            chosenSiblings: List<Pair<String, String>>,
        ): Boolean {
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

            for ((u, v) in chosenSiblings) {
                val pu = allParents[u].orEmpty()
                val pv = allParents[v].orEmpty()
                if (pu.size == 2 && pv.size == 2 && pu.none { it in pv }) return false
            }
            return true
        }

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

        // 5. PARENT_SIBLING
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

        // 6. SIBLING_CHILD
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

        // 7. FIRST_COUSIN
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

        // 9 & 10. Agnatic PARENT_FIRST_COUSIN (first -> pA -> gpA -> ggp <- pB <- second)
        // and agnatic FIRST_COUSIN_CHILD (first -> pA -> ggp <- gpB <- pB <- second).
        // Both branches must trace strictly through explicit FATHER links to a shared paternal ancestor.
        val fathersOf = candidateParentEdges.filter { it.role == ParentalRole.FATHER }.groupBy { it.childId }

        for (eAP in fathersOf[first].orEmpty()) {
            val pA = eAP.parentId
            if (pA == second) continue
            for (ePAG in fathersOf[pA].orEmpty()) {
                val gpA = ePAG.parentId
                if (gpA == first || gpA == second || gpA == pA) continue
                for (eGgpA in fathersOf[gpA].orEmpty()) {
                    val ggp = eGgpA.parentId
                    if (ggp == first || ggp == second || ggp == pA || ggp == gpA) continue
                    for (eBP in fathersOf[second].orEmpty()) {
                        val pB = eBP.parentId
                        if (pB == first || pB == pA || pB == gpA || pB == ggp) continue
                        for (eGgpB in fathersOf[pB].orEmpty()) {
                            if (eGgpB.parentId != ggp) continue
                            val edges = listOf(eAP, ePAG, eGgpA, eBP, eGgpB)
                            if (edges.any(::isDisputedParent) && isConsistent(edges, emptyList())) {
                                return FamilyKinshipKind.PARENT_FIRST_COUSIN
                            }
                        }
                    }
                }
            }
        }

        for (eAP in fathersOf[first].orEmpty()) {
            val pA = eAP.parentId
            if (pA == second) continue
            for (eGgpA in fathersOf[pA].orEmpty()) {
                val ggp = eGgpA.parentId
                if (ggp == first || ggp == second || ggp == pA) continue
                for (eBP in fathersOf[second].orEmpty()) {
                    val pB = eBP.parentId
                    if (pB == first || pB == pA || pB == ggp) continue
                    for (ePBG in fathersOf[pB].orEmpty()) {
                        val gpB = ePBG.parentId
                        if (gpB == first || gpB == second || gpB == pA || gpB == pB || gpB == ggp) continue
                        for (eGgpB in fathersOf[gpB].orEmpty()) {
                            if (eGgpB.parentId != ggp) continue
                            val edges = listOf(eAP, eGgpA, eBP, ePBG, eGgpB)
                            if (edges.any(::isDisputedParent) && isConsistent(edges, emptyList())) {
                                return FamilyKinshipKind.FIRST_COUSIN_CHILD
                            }
                        }
                    }
                }
            }
        }

        return null
    }

    companion object {
        const val MAX_DISPUTE_HOPS = 3

        /**
         * All core `#66` kinds (up to `FIRST_COUSIN`) prohibit proposals on both paternal and maternal sides.
         * `PARENT_FIRST_COUSIN` and `FIRST_COUSIN_CHILD` prohibit proposals only when the entire path traces
         * strictly through `FATHER` links to a shared paternal ancestor (agnatic descent).
         */
        fun isProhibitedPath(path: FamilyKinshipPath): Boolean = when (path.kind) {
            FamilyKinshipKind.PARENT_FIRST_COUSIN,
            FamilyKinshipKind.FIRST_COUSIN_CHILD,
            -> path.steps.isNotEmpty() && path.steps.all { step ->
                (step.relation == FamilyPathStepRelation.PARENT || step.relation == FamilyPathStepRelation.CHILD) &&
                    step.parentalRole == ParentalRole.FATHER
            }
            else -> true
        }

        private fun canonicalPair(a: String, b: String): Pair<String, String> =
            if (a <= b) a to b else b to a

        /**
         * Prepares native family evidence at [cutoffDay] once and merges verified curated pack edges on read
         * when [scenarioId] and [scenarioProfile] pass [VanillaCampaignVerifier.verifyAll].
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
            sessionEpoch: Long? = null,
            identities: HeroIdentityResolver = HeroIdentityResolver.EMPTY,
        ): PreparedFamilyEvidence {
            val nativeActive = edges.filter {
                it.campaignKey == campaignKey &&
                    !it.isReverted &&
                    it.observedDay <= cutoffDay &&
                    (it.endedDay == null || it.endedDay > cutoffDay)
            }
            val verification = scenarioId?.let {
                VanillaCampaignVerifier.verifyAll(
                    campaignKey = campaignKey,
                    scenarioId = it,
                    cutoffDay = cutoffDay,
                    familyEdges = nativeActive,
                    organizationEdges = organizationEdges,
                    organizationCoverage = organizationCoverage,
                    scenarioProfile = scenarioProfile,
                )
            }
            val curatedEdges = if (verification?.verified == true && verification.catalogues.isNotEmpty()) {
                verification.catalogues.flatMap { it.toReadOnlyEdges(campaignKey) }
            } else {
                emptyList()
            }
            val combinedRaw = if (curatedEdges.isEmpty()) nativeActive else nativeActive + curatedEdges
            val combined = if (identities.isEmpty) {
                combinedRaw
            } else {
                val seen = hashSetOf<String>()
                combinedRaw.mapNotNull { edge ->
                    val owner = identities.canonicalId(edge.ownerId)
                    val target = identities.canonicalId(edge.targetId)
                    if (owner == target) return@mapNotNull null
                    val key = "$owner|$target|${edge.source.name}|${edge.slot.name}|${edge.role.name}"
                    if (!seen.add(key)) return@mapNotNull null
                    if (owner == edge.ownerId && target == edge.targetId) edge else edge.copy(ownerId = owner, targetId = target)
                }
            }
            val resolvedCoverage = if (identities.isEmpty) {
                coverage
            } else {
                coverage.map { cov ->
                    val owner = identities.canonicalId(cov.ownerId)
                    if (owner == cov.ownerId) cov else cov.copy(ownerId = owner)
                }
            }
            io.github.hvtklab.heroai.server.logging.GraphPreparationDiagnostics.record(campaignKey, sessionEpoch, cutoffDay) {
                listOf(scenarioId, nativeActive, coverage, organizationEdges, organizationCoverage, scenarioProfile, identities.appliedCount)
            }
            val graph = FamilyKinshipResolver.prepare(campaignKey, cutoffDay, combined, resolvedCoverage)
            val keepRawForWriteCheck = !identities.isEmpty && !identities.isWriteConfirmed
            return PreparedFamilyEvidence(
                campaignKey = campaignKey,
                cutoffDay = cutoffDay,
                verification = verification,
                graph = graph,
                identities = identities,
                rawEdgesForUnaliasedCheck = if (keepRawForWriteCheck) combinedRaw else emptyList(),
                rawCoverageForUnaliasedCheck = if (keepRawForWriteCheck) coverage else emptyList(),
            )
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
        directBloodRelative: Boolean = false,
        familyEvidence: PreparedFamilyEvidence? = null,
    ): ProposalFamilyCheck = checkByIds(heroA.heroId, heroB.heroId, action, directBloodRelative, familyEvidence)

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
        directBloodRelative: Boolean = false,
        familyEvidence: PreparedFamilyEvidence?,
    ): Boolean = !check(heroA, heroB, ProposalKind.CONFESS, directBloodRelative, familyEvidence).isAllowed
}
