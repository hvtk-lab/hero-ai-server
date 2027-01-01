package io.github.hvtklab.heroai.server.domain.social

import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.FamilyCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceDirection
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceStep
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipExplanation
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipKind
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipPath
import io.github.hvtklab.heroai.server.domain.social.model.FamilyPathStep
import io.github.hvtklab.heroai.server.domain.social.model.FamilyPathStepRelation
import io.github.hvtklab.heroai.server.domain.social.model.FamilyQuarantineReason
import io.github.hvtklab.heroai.server.domain.social.model.FamilySlotCoverage
import io.github.hvtklab.heroai.server.domain.social.model.KinshipLineage
import io.github.hvtklab.heroai.server.domain.social.model.ParentalRole
import io.github.hvtklab.heroai.server.domain.social.model.QuarantinedFamilyClaim
import io.github.hvtklab.heroai.server.domain.social.model.SiblingCertainty
import io.github.hvtklab.heroai.server.infra.database.dao.FamilyEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity

/**
 * Pure, deterministic read-side resolver for directed family evidence at a cutoff day.
 *
 * Reads only `family_evidence_edges` and `family_evidence_coverage` — never `special_relations`,
 * adoption, marriage, oaths, clan recognition, or surnames.
 * Unknown effective dates remain `null` and are never populated from `observedDay`.
 */
object FamilyKinshipResolver {
    fun prepare(
        campaignKey: String,
        cutoffDay: Int,
        edges: List<FamilyEvidenceEdgeEntity>,
        coverage: List<FamilyEvidenceCoverageEntity> = emptyList(),
    ): PreparedFamilyGraph {
        val activeEdges = edges
            .asSequence()
            .filter { it.campaignKey == campaignKey && !it.isReverted }
            .filter { it.observedDay <= cutoffDay && (it.endedDay == null || it.endedDay > cutoffDay) }
            .map { CanonicalEdge.from(it) }
            .distinct()
            .sortedWith(canonicalEdgeOrder)
            .toList()

        val quarantineReasons = linkedMapOf<CanonicalEdge, MutableSet<FamilyQuarantineReason>>()
        fun quarantine(edge: CanonicalEdge, reason: FamilyQuarantineReason) {
            quarantineReasons.getOrPut(edge) { linkedSetOf() }.add(reason)
        }

        val parentClaims = mutableListOf<ParentClaim>()
        val siblingClaims = mutableListOf<CanonicalEdge>()

        for (edge in activeEdges) {
            when (edge.role) {
                FamilyEdgeRole.FATHER -> {
                    if (edge.ownerId == edge.targetId) {
                        quarantine(edge, FamilyQuarantineReason.SELF_PARENTAGE)
                    } else {
                        parentClaims += ParentClaim(edge.ownerId, edge.targetId, ParentalRole.FATHER, edge)
                    }
                }
                FamilyEdgeRole.MOTHER -> {
                    if (edge.ownerId == edge.targetId) {
                        quarantine(edge, FamilyQuarantineReason.SELF_PARENTAGE)
                    } else {
                        parentClaims += ParentClaim(edge.ownerId, edge.targetId, ParentalRole.MOTHER, edge)
                    }
                }
                FamilyEdgeRole.CHILD -> {
                    if (edge.ownerId == edge.targetId) {
                        quarantine(edge, FamilyQuarantineReason.SELF_PARENTAGE)
                    } else {
                        // Reverse CHILD edge never guesses FATHER or MOTHER.
                        parentClaims += ParentClaim(edge.targetId, edge.ownerId, ParentalRole.UNSPECIFIED, edge)
                    }
                }
                FamilyEdgeRole.BROTHER,
                FamilyEdgeRole.SISTER,
                FamilyEdgeRole.SIBLING,
                -> {
                    if (edge.ownerId == edge.targetId) {
                        quarantine(edge, FamilyQuarantineReason.SELF_SIBLING)
                    } else {
                        siblingClaims += edge
                    }
                }
                FamilyEdgeRole.UNKNOWN -> Unit
            }
        }

        // Check per-child role conflicts across all non-self parent claims (arrival-order independent).
        val claimsByChild = parentClaims.groupBy { it.childId }
        for ((_, claims) in claimsByChild) {
            val claimsByParent = claims.groupBy { it.parentId }

            // Same hero listed as both FATHER and MOTHER for the same child.
            for ((_, pairClaims) in claimsByParent) {
                val roles = pairClaims.map { it.parentalRole }.toSet()
                if (ParentalRole.FATHER in roles && ParentalRole.MOTHER in roles) {
                    pairClaims.forEach { quarantine(it.edge, FamilyQuarantineReason.DUAL_PARENTAL_ROLE) }
                }
            }

            // > 1 distinct father for the same child (quarantine those father claims and reverse CHILD edges).
            val fatherIds = claims.filter { it.parentalRole == ParentalRole.FATHER }.map { it.parentId }.toSet()
            if (fatherIds.size > 1) {
                claims.filter { it.parentId in fatherIds }
                    .forEach { quarantine(it.edge, FamilyQuarantineReason.CONFLICTING_FATHER) }
            }

            // > 1 distinct mother for the same child (quarantine those mother claims and reverse CHILD edges).
            val motherIds = claims.filter { it.parentalRole == ParentalRole.MOTHER }.map { it.parentId }.toSet()
            if (motherIds.size > 1) {
                claims.filter { it.parentId in motherIds }
                    .forEach { quarantine(it.edge, FamilyQuarantineReason.CONFLICTING_MOTHER) }
            }

            // Evaluate > 2 total distinct parents on remaining unquarantined claims so a clean
            // single maternal line survives when the paternal slot has two competing fathers.
            val remaining = claims.filter { it.edge !in quarantineReasons }
            val distinctRemainingParents = remaining.map { it.parentId }.toSet()
            if (distinctRemainingParents.size > 2) {
                remaining.forEach { quarantine(it.edge, FamilyQuarantineReason.TOO_MANY_PARENTS) }
            }
        }

        // Detect parent-child cycles symmetrically using Tarjan's SCC algorithm on remaining claims.
        val acyclicCandidates = parentClaims.filter { it.edge !in quarantineReasons }
        val cyclePairs = findCycleParentPairs(acyclicCandidates)
        if (cyclePairs.isNotEmpty()) {
            for (claim in acyclicCandidates) {
                if (ChildParentPair(claim.childId, claim.parentId) in cyclePairs) {
                    quarantine(claim.edge, FamilyQuarantineReason.ANCESTRY_CYCLE)
                }
            }
        }

        val cleanParentClaims = parentClaims.filter { it.edge !in quarantineReasons }

        // Build clean parent and child link maps (grouping all supporting evidence per pair).
        val parentLinks = linkedMapOf<String, LinkedHashMap<String, CleanParentLink>>()
        val childLinks = linkedMapOf<String, LinkedHashMap<String, CleanParentLink>>()
        for ((pair, claims) in cleanParentClaims.groupBy { ChildParentPair(it.childId, it.parentId) }) {
            val resolvedRole = when {
                claims.any { it.parentalRole == ParentalRole.FATHER } -> ParentalRole.FATHER
                claims.any { it.parentalRole == ParentalRole.MOTHER } -> ParentalRole.MOTHER
                else -> ParentalRole.UNSPECIFIED
            }
            val link = CleanParentLink(
                childId = pair.childId,
                parentId = pair.parentId,
                parentalRole = resolvedRole,
                claims = claims.sortedWith(compareBy({ it.edge }, { it.parentalRole.name })),
            )
            parentLinks.getOrPut(pair.childId) { linkedMapOf() }[pair.parentId] = link
            childLinks.getOrPut(pair.parentId) { linkedMapOf() }[pair.childId] = link
        }

        // Only two complete, disjoint parent sets disprove an explicit biological sibling claim.
        for (edge in siblingClaims) {
            val left = parentLinks[edge.ownerId].orEmpty()
            val right = parentLinks[edge.targetId].orEmpty()
            if (left.size == 2 && right.size == 2 && left.keys.none { it in right }) {
                quarantine(edge, FamilyQuarantineReason.DISJOINT_SIBLING_PARENTS)
            }
        }
        val cleanSiblingClaims = siblingClaims.filter { it !in quarantineReasons }

        // Index explicit sibling evidence symmetrically (preserving original owner, target, role, and direction).
        val explicitSiblings = linkedMapOf<String, LinkedHashMap<String, MutableList<CanonicalEdge>>>()
        for (edge in cleanSiblingClaims) {
            explicitSiblings.getOrPut(edge.ownerId) { linkedMapOf() }
                .getOrPut(edge.targetId) { mutableListOf() }
                .add(edge)
            explicitSiblings.getOrPut(edge.targetId) { linkedMapOf() }
                .getOrPut(edge.ownerId) { mutableListOf() }
                .add(edge)
        }

        val coverageByOwner = coverage
            .asSequence()
            .filter { it.campaignKey == campaignKey && !it.isReverted && it.observedDay <= cutoffDay }
            .map {
                FamilySlotCoverage(
                    ownerId = it.ownerId,
                    source = it.source,
                    slot = it.slot,
                    status = it.status,
                    observedDay = it.observedDay,
                )
            }
            .distinct()
            .groupBy { it.ownerId }

        val adjacency = linkedMapOf<String, MutableSet<String>>()
        for (claim in parentClaims) {
            adjacency.getOrPut(claim.childId) { linkedSetOf() }.add(claim.parentId)
            adjacency.getOrPut(claim.parentId) { linkedSetOf() }.add(claim.childId)
        }
        for (edge in siblingClaims) {
            adjacency.getOrPut(edge.ownerId) { linkedSetOf() }.add(edge.targetId)
            adjacency.getOrPut(edge.targetId) { linkedSetOf() }.add(edge.ownerId)
        }

        return PreparedFamilyGraph(
            campaignKey = campaignKey,
            cutoffDay = cutoffDay,
            parentClaims = parentClaims,
            siblingClaims = siblingClaims,
            quarantineReasons = quarantineReasons,
            parentLinks = parentLinks,
            childLinks = childLinks,
            explicitSiblings = explicitSiblings,
            coverageByOwner = coverageByOwner,
            adjacency = adjacency,
        )
    }

    /**
     * Reusable prepared kinship graph built once per immutable evidence snapshot (F3).
     * Shared by [FamilyKinshipResolver.resolve] and `ProposalEligibility` to avoid repeated
     * conflict classification and graph construction across candidate pairs.
     */
    class PreparedFamilyGraph internal constructor(
        val campaignKey: String,
        val cutoffDay: Int,
        private val parentClaims: List<ParentClaim>,
        private val siblingClaims: List<CanonicalEdge>,
        private val quarantineReasons: Map<CanonicalEdge, Set<FamilyQuarantineReason>>,
        private val parentLinks: Map<String, Map<String, CleanParentLink>>,
        private val childLinks: Map<String, Map<String, CleanParentLink>>,
        private val explicitSiblings: Map<String, Map<String, List<CanonicalEdge>>>,
        private val coverageByOwner: Map<String, List<FamilySlotCoverage>>,
        private val adjacency: Map<String, Set<String>>,
    ) {
        internal data class RawParentLink(val childId: String, val parentId: String, val role: ParentalRole)

        internal val cleanParentLinks: Set<RawParentLink> by lazy {
            parentLinks.values.flatMapTo(linkedSetOf()) { map ->
                map.values.map { RawParentLink(it.childId, it.parentId, it.parentalRole) }
            }
        }

        internal val cleanSiblingPairs: Set<Pair<String, String>> by lazy {
            explicitSiblings.entries.flatMapTo(linkedSetOf()) { (u, map) ->
                map.keys.map { v -> if (u <= v) u to v else v to u }
            }
        }

        internal val nonSelfParentClaims: List<RawParentLink> by lazy {
            parentClaims.mapTo(linkedSetOf()) { RawParentLink(it.childId, it.parentId, it.parentalRole) }.toList()
        }

        internal val nonSelfSiblingPairs: List<Pair<String, String>> by lazy {
            siblingClaims.mapTo(linkedSetOf()) { e ->
                if (e.ownerId <= e.targetId) e.ownerId to e.targetId else e.targetId to e.ownerId
            }.toList()
        }

        internal fun twoHopNeighborhood(heroA: String, heroB: String, maxHops: Int = 2): Set<String> {
            val reached = hashSetOf<String>()
            for (seed in listOf(heroA, heroB)) {
                reached += seed
                var frontier = setOf(seed)
                repeat(maxHops) {
                    val next = hashSetOf<String>()
                    for (u in frontier) {
                        for (v in adjacency[u].orEmpty()) {
                            if (reached.add(v)) next += v
                        }
                    }
                    frontier = next
                }
            }
            return reached
        }

        /**
         * Bounded clean-edge BFS around [heroId] up to [maxHops] (default 5, covering all ten
         * supported kinship kinds including five-hop first-cousin-once-removed paths) without
         * scanning campaign-wide pairs or traversing quarantined edges.
         */
        internal fun cleanNeighborhood(heroId: String, maxHops: Int = 5): Set<String> {
            val reached = linkedSetOf(heroId)
            var frontier = setOf(heroId)
            repeat(maxHops) {
                if (frontier.isEmpty()) return@repeat
                val next = hashSetOf<String>()
                for (u in frontier) {
                    for (v in parentLinks[u]?.keys.orEmpty()) {
                        if (reached.add(v)) next += v
                    }
                    for (v in childLinks[u]?.keys.orEmpty()) {
                        if (reached.add(v)) next += v
                    }
                    for (v in explicitSiblings[u]?.keys.orEmpty()) {
                        if (reached.add(v)) next += v
                    }
                }
                frontier = next
            }
            reached.remove(heroId)
            return reached
        }

        internal fun hasEvidenceForHero(heroId: String): Boolean =
            heroId in parentLinks || heroId in childLinks || heroId in explicitSiblings ||
                parentClaims.any { it.childId == heroId || it.parentId == heroId } ||
                siblingClaims.any { it.ownerId == heroId || it.targetId == heroId }

        fun resolve(heroAId: String, heroBId: String): FamilyKinshipExplanation =
            resolveFromPrepared(this, heroAId, heroBId)

        /** Confirmed biological children observed across all edges (including deceased, off-roster, and generated). */
        fun childrenOf(heroId: String): Set<String> = childLinks[heroId]?.keys.orEmpty()

        /**
         * Determines whether two heroes share a biological child across all recorded family evidence
         * (never filtered to the active roster). Returns `UNKNOWN` if either parent lacks confirmed
         * `CHILDREN` slot coverage or has a quarantined claim touching a shared candidate child.
         */
        fun sharedChildStatus(
            heroAId: String,
            heroBId: String,
            liveListsReadNow: Boolean = false,
        ): SharedChildResult {
            val cleanA = childrenOf(heroAId)
            val cleanB = childrenOf(heroBId)
            val shared = cleanA intersect cleanB
            if (shared.isNotEmpty()) return SharedChildResult.PRESENT

            val claimedChildrenA = parentClaims.asSequence()
                .filter { it.parentId == heroAId }
                .mapTo(hashSetOf()) { it.childId }
            val claimedChildrenB = parentClaims.asSequence()
                .filter { it.parentId == heroBId }
                .mapTo(hashSetOf()) { it.childId }
            if ((claimedChildrenA intersect claimedChildrenB).isNotEmpty()) {
                return SharedChildResult.UNKNOWN
            }

            fun hasCompleteChildren(id: String): Boolean {
                val liveChildrenCov = coverageByOwner[id].orEmpty()
                    .filter { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.CHILDREN }
                if (liveChildrenCov.isEmpty()) return false
                val latest = liveChildrenCov.maxByOrNull { it.observedDay } ?: return false
                // Persistence records changes of coverage. A repeated live read can confirm an older transition.
                if (!liveListsReadNow && latest.observedDay != cutoffDay) return false
                return latest.status == FamilyCoverageStatus.PRESENT || latest.status == FamilyCoverageStatus.EMPTY
            }

            return if (hasCompleteChildren(heroAId) && hasCompleteChildren(heroBId)) {
                SharedChildResult.ABSENT
            } else {
                SharedChildResult.UNKNOWN
            }
        }

        /**
         * Derives a direct blood [SpecialRelationType] for `(ownerId -> partnerId)` strictly from
         * confirmed graph paths, using explicit parental/sibling role or explicit partner gender only.
         * Never guesses an ambiguous role.
         */
        fun directBloodRole(
            ownerId: String,
            partnerId: String,
            partnerGender: HeroGender = HeroGender.UNKNOWN,
        ): SpecialRelationType? {
            val paths = resolve(ownerId, partnerId).supportedPaths
            for (path in paths) {
                when (path.kind) {
                    FamilyKinshipKind.PARENT -> return when (path.parentalRole) {
                        ParentalRole.FATHER -> SpecialRelationType.FATHER
                        ParentalRole.MOTHER -> SpecialRelationType.MOTHER
                        ParentalRole.UNSPECIFIED, null -> when (partnerGender) {
                            HeroGender.MALE -> SpecialRelationType.FATHER
                            HeroGender.FEMALE -> SpecialRelationType.MOTHER
                            HeroGender.UNKNOWN -> null
                        }
                    }
                    FamilyKinshipKind.CHILD -> return SpecialRelationType.CHILD
                    FamilyKinshipKind.SIBLING -> return when (path.explicitSiblingRole) {
                        FamilyEdgeRole.BROTHER -> SpecialRelationType.BROTHER
                        FamilyEdgeRole.SISTER -> SpecialRelationType.SISTER
                        else -> when (partnerGender) {
                            HeroGender.MALE -> SpecialRelationType.BROTHER
                            HeroGender.FEMALE -> SpecialRelationType.SISTER
                            HeroGender.UNKNOWN -> null
                        }
                    }
                    else -> Unit
                }
            }
            return null
        }

        enum class SharedChildResult { PRESENT, ABSENT, UNKNOWN }

        internal fun resolveWithMaps(heroAId: String, heroBId: String): FamilyKinshipExplanation {
            // Build supported paths from heroA to heroB.
            val paths = mutableListOf<FamilyKinshipPath>()
            if (heroAId != heroBId) {
                // 1. Direct PARENT (heroB is parent of heroA)
                parentLinks[heroAId]?.get(heroBId)?.let { link ->
                    paths += FamilyKinshipPath(
                        kind = FamilyKinshipKind.PARENT,
                        fromHeroId = heroAId,
                        toHeroId = heroBId,
                        lineage = link.parentalRole.toLineage(),
                        parentalRole = link.parentalRole,
                        steps = listOf(link.toChildToParentStep()),
                    )
                }

                // 2. Direct CHILD (heroB is child of heroA)
                childLinks[heroAId]?.get(heroBId)?.let { link ->
                    paths += FamilyKinshipPath(
                        kind = FamilyKinshipKind.CHILD,
                        fromHeroId = heroAId,
                        toHeroId = heroBId,
                        lineage = link.parentalRole.toLineage(),
                        parentalRole = link.parentalRole,
                        steps = listOf(link.toParentToChildStep()),
                    )
                }

                // 3. SIBLING (derived via shared parent and/or explicit sibling report)
                val siblings = assessSiblings(heroAId, heroBId, parentLinks)
                val sharedParents = (parentLinks[heroAId]?.keys.orEmpty() intersect parentLinks[heroBId]?.keys.orEmpty())
                    .sorted()
                for (parentId in sharedParents) {
                    val linkA = parentLinks.getValue(heroAId).getValue(parentId)
                    val linkB = parentLinks.getValue(heroBId).getValue(parentId)
                    val lineage = if (linkA.parentalRole == linkB.parentalRole) {
                        linkA.parentalRole.toLineage()
                    } else {
                        KinshipLineage.UNSPECIFIED
                    }
                    paths += FamilyKinshipPath(
                        kind = FamilyKinshipKind.SIBLING,
                        fromHeroId = heroAId,
                        toHeroId = heroBId,
                        lineage = lineage,
                        siblingCertainty = siblings.certainty,
                        classificationEvidence = siblings.evidence,
                        steps = listOf(linkA.toChildToParentStep(), linkB.toParentToChildStep()),
                    )
                }
                explicitSiblings[heroAId]?.get(heroBId)?.takeIf { it.isNotEmpty() }?.let { sibEdges ->
                    paths += FamilyKinshipPath(
                        kind = FamilyKinshipKind.SIBLING,
                        fromHeroId = heroAId,
                        toHeroId = heroBId,
                        lineage = KinshipLineage.UNSPECIFIED,
                        siblingCertainty = siblings.certainty,
                        classificationEvidence = siblings.evidence,
                        explicitSiblingRole = resolveForwardSiblingRole(heroAId, sibEdges),
                        steps = listOf(buildExplicitSiblingStep(heroAId, heroBId, sibEdges)),
                    )
                }

                // 4. GRANDPARENT (heroB is grandparent of heroA)
                for ((parentId, linkAP) in parentLinks[heroAId].orEmpty().toSortedMap()) {
                    if (parentId == heroBId) continue
                    val linkPGrand = parentLinks[parentId]?.get(heroBId) ?: continue
                    paths += FamilyKinshipPath(
                        kind = FamilyKinshipKind.GRANDPARENT,
                        fromHeroId = heroAId,
                        toHeroId = heroBId,
                        lineage = linkAP.parentalRole.toLineage(),
                        steps = listOf(linkAP.toChildToParentStep(), linkPGrand.toChildToParentStep()),
                    )
                }

                // 5. GRANDCHILD (heroB is grandchild of heroA)
                for ((childId, linkAC) in childLinks[heroAId].orEmpty().toSortedMap()) {
                    if (childId == heroBId) continue
                    val linkCGrand = childLinks[childId]?.get(heroBId) ?: continue
                    paths += FamilyKinshipPath(
                        kind = FamilyKinshipKind.GRANDCHILD,
                        fromHeroId = heroAId,
                        toHeroId = heroBId,
                        lineage = linkCGrand.parentalRole.toLineage(),
                        steps = listOf(linkAC.toParentToChildStep(), linkCGrand.toParentToChildStep()),
                    )
                }

                // 6. PARENT_SIBLING (heroB is a sibling of a parent of heroA)
                for ((parentId, linkAP) in parentLinks[heroAId].orEmpty().toSortedMap()) {
                    if (parentId == heroBId) continue
                    val sibs = assessSiblings(parentId, heroBId, parentLinks)
                    val sharedGps = (parentLinks[parentId]?.keys.orEmpty() intersect parentLinks[heroBId]?.keys.orEmpty())
                        .filter { it != heroAId && it != parentId && it != heroBId }
                        .sorted()
                    for (gpId in sharedGps) {
                        val linkPGp = parentLinks.getValue(parentId).getValue(gpId)
                        val linkGpB = parentLinks.getValue(heroBId).getValue(gpId)
                        paths += FamilyKinshipPath(
                            kind = FamilyKinshipKind.PARENT_SIBLING,
                            fromHeroId = heroAId,
                            toHeroId = heroBId,
                            lineage = linkAP.parentalRole.toLineage(),
                            siblingCertainty = sibs.certainty,
                            classificationEvidence = sibs.evidence,
                            steps = listOf(
                                linkAP.toChildToParentStep(),
                                linkPGp.toChildToParentStep(),
                                linkGpB.toParentToChildStep(),
                            ),
                        )
                    }
                    explicitSiblings[parentId]?.get(heroBId)?.takeIf { it.isNotEmpty() }?.let { sibEdges ->
                        paths += FamilyKinshipPath(
                            kind = FamilyKinshipKind.PARENT_SIBLING,
                            fromHeroId = heroAId,
                            toHeroId = heroBId,
                            lineage = linkAP.parentalRole.toLineage(),
                            siblingCertainty = sibs.certainty,
                            classificationEvidence = sibs.evidence,
                            explicitSiblingRole = resolveForwardSiblingRole(parentId, sibEdges),
                            steps = listOf(
                                linkAP.toChildToParentStep(),
                                buildExplicitSiblingStep(parentId, heroBId, sibEdges),
                            ),
                        )
                    }
                }

                // 7. SIBLING_CHILD (heroA is a sibling of a parent of heroB)
                for ((parentBId, linkPB) in parentLinks[heroBId].orEmpty().toSortedMap()) {
                    if (parentBId == heroAId) continue
                    val sibs = assessSiblings(heroAId, parentBId, parentLinks)
                    val sharedGps = (parentLinks[heroAId]?.keys.orEmpty() intersect parentLinks[parentBId]?.keys.orEmpty())
                        .filter { it != heroAId && it != heroBId && it != parentBId }
                        .sorted()
                    for (gpId in sharedGps) {
                        val linkAGp = parentLinks.getValue(heroAId).getValue(gpId)
                        val linkGpP = parentLinks.getValue(parentBId).getValue(gpId)
                        paths += FamilyKinshipPath(
                            kind = FamilyKinshipKind.SIBLING_CHILD,
                            fromHeroId = heroAId,
                            toHeroId = heroBId,
                            lineage = linkPB.parentalRole.toLineage(),
                            siblingCertainty = sibs.certainty,
                            classificationEvidence = sibs.evidence,
                            steps = listOf(
                                linkAGp.toChildToParentStep(),
                                linkGpP.toParentToChildStep(),
                                linkPB.toParentToChildStep(),
                            ),
                        )
                    }
                    explicitSiblings[heroAId]?.get(parentBId)?.takeIf { it.isNotEmpty() }?.let { sibEdges ->
                        paths += FamilyKinshipPath(
                            kind = FamilyKinshipKind.SIBLING_CHILD,
                            fromHeroId = heroAId,
                            toHeroId = heroBId,
                            lineage = linkPB.parentalRole.toLineage(),
                            siblingCertainty = sibs.certainty,
                            classificationEvidence = sibs.evidence,
                            explicitSiblingRole = resolveForwardSiblingRole(heroAId, sibEdges),
                            steps = listOf(
                                buildExplicitSiblingStep(heroAId, parentBId, sibEdges),
                                linkPB.toParentToChildStep(),
                            ),
                        )
                    }
                }

                // 8. FIRST_COUSIN (distinct parents PA of heroA and PB of heroB are siblings)
                for ((parentAId, linkAPA) in parentLinks[heroAId].orEmpty().toSortedMap()) {
                    if (parentAId == heroBId) continue
                    for ((parentBId, linkPBB) in parentLinks[heroBId].orEmpty().toSortedMap()) {
                        if (parentBId == heroAId || parentBId == parentAId) continue
                        val sibs = assessSiblings(parentAId, parentBId, parentLinks)
                        val sharedGps = (parentLinks[parentAId]?.keys.orEmpty() intersect parentLinks[parentBId]?.keys.orEmpty())
                            .filter { it != heroAId && it != heroBId && it != parentAId && it != parentBId }
                            .sorted()
                        for (gpId in sharedGps) {
                            val linkPAGp = parentLinks.getValue(parentAId).getValue(gpId)
                            val linkGpPB = parentLinks.getValue(parentBId).getValue(gpId)
                            paths += FamilyKinshipPath(
                                kind = FamilyKinshipKind.FIRST_COUSIN,
                                fromHeroId = heroAId,
                                toHeroId = heroBId,
                                lineage = linkAPA.parentalRole.toLineage(),
                                siblingCertainty = sibs.certainty,
                                classificationEvidence = sibs.evidence,
                                steps = listOf(
                                    linkAPA.toChildToParentStep(),
                                    linkPAGp.toChildToParentStep(),
                                    linkGpPB.toParentToChildStep(),
                                    linkPBB.toParentToChildStep(),
                                ),
                            )
                        }
                        explicitSiblings[parentAId]?.get(parentBId)?.takeIf { it.isNotEmpty() }?.let { sibEdges ->
                            paths += FamilyKinshipPath(
                                kind = FamilyKinshipKind.FIRST_COUSIN,
                                fromHeroId = heroAId,
                                toHeroId = heroBId,
                                lineage = linkAPA.parentalRole.toLineage(),
                                siblingCertainty = sibs.certainty,
                                classificationEvidence = sibs.evidence,
                                explicitSiblingRole = resolveForwardSiblingRole(parentAId, sibEdges),
                                steps = listOf(
                                    linkAPA.toChildToParentStep(),
                                    buildExplicitSiblingStep(parentAId, parentBId, sibEdges),
                                    linkPBB.toParentToChildStep(),
                                ),
                            )
                        }
                    }
                }

                // 9. PARENT_FIRST_COUSIN (heroB is a first cousin of a parent of heroA, e.g., Cao Pi -> Cao Ren)
                for ((parentAId, linkAPA) in parentLinks[heroAId].orEmpty().toSortedMap()) {
                    if (parentAId == heroBId) continue
                    for ((gpAId, linkPAGpA) in parentLinks[parentAId].orEmpty().toSortedMap()) {
                        if (gpAId == heroAId || gpAId == heroBId || gpAId == parentAId) continue
                        for ((parentBId, linkPBB) in parentLinks[heroBId].orEmpty().toSortedMap()) {
                            if (parentBId == heroAId || parentBId == parentAId || parentBId == gpAId) continue
                            val sibs = assessSiblings(gpAId, parentBId, parentLinks)
                            val sharedGgps = (parentLinks[gpAId]?.keys.orEmpty() intersect parentLinks[parentBId]?.keys.orEmpty())
                                .filter { it != heroAId && it != heroBId && it != parentAId && it != gpAId && it != parentBId }
                                .sorted()
                            for (ggpId in sharedGgps) {
                                val linkGpAGgp = parentLinks.getValue(gpAId).getValue(ggpId)
                                val linkGgpPB = parentLinks.getValue(parentBId).getValue(ggpId)
                                paths += FamilyKinshipPath(
                                    kind = FamilyKinshipKind.PARENT_FIRST_COUSIN,
                                    fromHeroId = heroAId,
                                    toHeroId = heroBId,
                                    lineage = linkAPA.parentalRole.toLineage(),
                                    siblingCertainty = sibs.certainty,
                                    classificationEvidence = sibs.evidence,
                                    steps = listOf(
                                        linkAPA.toChildToParentStep(),
                                        linkPAGpA.toChildToParentStep(),
                                        linkGpAGgp.toChildToParentStep(),
                                        linkGgpPB.toParentToChildStep(),
                                        linkPBB.toParentToChildStep(),
                                    ),
                                )
                            }
                            explicitSiblings[gpAId]?.get(parentBId)?.takeIf { it.isNotEmpty() }?.let { sibEdges ->
                                paths += FamilyKinshipPath(
                                    kind = FamilyKinshipKind.PARENT_FIRST_COUSIN,
                                    fromHeroId = heroAId,
                                    toHeroId = heroBId,
                                    lineage = linkAPA.parentalRole.toLineage(),
                                    siblingCertainty = sibs.certainty,
                                    classificationEvidence = sibs.evidence,
                                    explicitSiblingRole = resolveForwardSiblingRole(gpAId, sibEdges),
                                    steps = listOf(
                                        linkAPA.toChildToParentStep(),
                                        linkPAGpA.toChildToParentStep(),
                                        buildExplicitSiblingStep(gpAId, parentBId, sibEdges),
                                        linkPBB.toParentToChildStep(),
                                    ),
                                )
                            }
                        }
                    }
                }

                // 10. FIRST_COUSIN_CHILD (heroB is a child of a first cousin of heroA, e.g., Cao Ren -> Cao Pi / Cao Cao -> Cao Xiu)
                for ((parentAId, linkAPA) in parentLinks[heroAId].orEmpty().toSortedMap()) {
                    if (parentAId == heroBId) continue
                    for ((parentBId, linkPBB) in parentLinks[heroBId].orEmpty().toSortedMap()) {
                        if (parentBId == heroAId || parentBId == parentAId) continue
                        for ((gpBId, linkPBGpB) in parentLinks[parentBId].orEmpty().toSortedMap()) {
                            if (gpBId == heroAId || gpBId == heroBId || gpBId == parentAId || gpBId == parentBId) continue
                            val sibs = assessSiblings(parentAId, gpBId, parentLinks)
                            val sharedGgps = (parentLinks[parentAId]?.keys.orEmpty() intersect parentLinks[gpBId]?.keys.orEmpty())
                                .filter { it != heroAId && it != heroBId && it != parentAId && it != parentBId && it != gpBId }
                                .sorted()
                            for (ggpId in sharedGgps) {
                                val linkPAGgp = parentLinks.getValue(parentAId).getValue(ggpId)
                                val linkGgpGpB = parentLinks.getValue(gpBId).getValue(ggpId)
                                paths += FamilyKinshipPath(
                                    kind = FamilyKinshipKind.FIRST_COUSIN_CHILD,
                                    fromHeroId = heroAId,
                                    toHeroId = heroBId,
                                    lineage = linkAPA.parentalRole.toLineage(),
                                    siblingCertainty = sibs.certainty,
                                    classificationEvidence = sibs.evidence,
                                    steps = listOf(
                                        linkAPA.toChildToParentStep(),
                                        linkPAGgp.toChildToParentStep(),
                                        linkGgpGpB.toParentToChildStep(),
                                        linkPBGpB.toParentToChildStep(),
                                        linkPBB.toParentToChildStep(),
                                    ),
                                )
                            }
                            explicitSiblings[parentAId]?.get(gpBId)?.takeIf { it.isNotEmpty() }?.let { sibEdges ->
                                paths += FamilyKinshipPath(
                                    kind = FamilyKinshipKind.FIRST_COUSIN_CHILD,
                                    fromHeroId = heroAId,
                                    toHeroId = heroBId,
                                    lineage = linkAPA.parentalRole.toLineage(),
                                    siblingCertainty = sibs.certainty,
                                    classificationEvidence = sibs.evidence,
                                    explicitSiblingRole = resolveForwardSiblingRole(parentAId, sibEdges),
                                    steps = listOf(
                                        linkAPA.toChildToParentStep(),
                                        buildExplicitSiblingStep(parentAId, gpBId, sibEdges),
                                        linkPBGpB.toParentToChildStep(),
                                        linkPBB.toParentToChildStep(),
                                    ),
                                )
                            }
                        }
                    }
                }
            }

            // Scope quarantined claims to the connected component(s) touching heroA or heroB.
            val relevantHeroes = linkedSetOf<String>()
            val queue = ArrayDeque<String>()
            for (seed in listOf(heroAId, heroBId)) {
                if (relevantHeroes.add(seed)) queue.add(seed)
            }
            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                for (next in adjacency[current].orEmpty()) {
                    if (relevantHeroes.add(next)) queue.add(next)
                }
            }
            val quarantined = quarantineReasons.entries
                .filter { (edge, _) -> edge.ownerId in relevantHeroes || edge.targetId in relevantHeroes }
                .sortedWith(compareBy { it.key })
                .map { (edge, reasons) ->
                    QuarantinedFamilyClaim(
                        ownerId = edge.ownerId,
                        targetId = edge.targetId,
                        source = edge.source,
                        slot = edge.slot,
                        role = edge.role,
                        observedDay = edge.observedDay,
                        effectiveDay = null,
                        reasons = reasons.toSortedSet().toSet(),
                        unknownCode = edge.unknownCode,
                    )
                }

            val sortedPaths = paths.sortedWith(kinshipPathOrder).map { path ->
                if (path.classificationEvidence.isEmpty()) return@map path
                val onPath = path.steps.flatMap { step ->
                    step.evidence.map { it.copy(direction = FamilyEvidenceDirection.FORWARD) }
                }.toSet()
                path.copy(classificationEvidence = path.classificationEvidence.distinct().filterNot { it in onPath })
            }

            val coverageHeroes = buildSet {
                add(heroAId)
                add(heroBId)
                for (path in sortedPaths) {
                    for (step in path.steps) {
                        add(step.fromHeroId)
                        add(step.toHeroId)
                    }
                }
                for (claim in quarantined) {
                    add(claim.ownerId)
                    add(claim.targetId)
                }
            }

            val relevantCoverage = coverageHeroes
                .flatMap { coverageByOwner[it].orEmpty() }
                .sortedWith(compareBy({ it.ownerId }, { it.source.name }, { it.slot.name }, { it.observedDay }))

            return FamilyKinshipExplanation(
                campaignKey = campaignKey,
                heroAId = heroAId,
                heroBId = heroBId,
                cutoffDay = cutoffDay,
                supportedPaths = sortedPaths,
                quarantinedClaims = quarantined,
                coverage = relevantCoverage,
            )
        }
    }

    private fun resolveFromPrepared(
        graph: PreparedFamilyGraph,
        heroAId: String,
        heroBId: String,
    ): FamilyKinshipExplanation = graph.resolveWithMaps(heroAId, heroBId)

    fun resolve(
        campaignKey: String,
        heroAId: String,
        heroBId: String,
        cutoffDay: Int,
        edges: List<FamilyEvidenceEdgeEntity>,
        coverage: List<FamilyEvidenceCoverageEntity> = emptyList(),
    ): FamilyKinshipExplanation =
        prepare(campaignKey, cutoffDay, edges, coverage).resolve(heroAId, heroBId)

    private data class SiblingAssessment(
        val certainty: SiblingCertainty,
        val evidence: List<FamilyEvidenceStep>,
    )

    private fun assessSiblings(
        heroAId: String,
        heroBId: String,
        parentLinks: Map<String, Map<String, CleanParentLink>>,
    ): SiblingAssessment {
        val parentsA = parentLinks[heroAId]?.keys.orEmpty()
        val parentsB = parentLinks[heroBId]?.keys.orEmpty()
        val shared = parentsA intersect parentsB
        val certainty = when {
            shared.size >= 2 -> SiblingCertainty.FULL
            shared.size == 1 && (parentsA - shared).isNotEmpty() && (parentsB - shared).isNotEmpty() -> SiblingCertainty.HALF
            else -> SiblingCertainty.UNRESOLVED
        }
        val evidence = if (certainty == SiblingCertainty.UNRESOLVED) {
            emptyList()
        } else {
            listOf(heroAId, heroBId).flatMap { id ->
                parentLinks.getValue(id).values.flatMap { link -> link.claims.map { it.edge.asObservation() } }
            }
        }
        return SiblingAssessment(certainty, evidence)
    }

    private fun resolveForwardSiblingRole(fromHeroId: String, edges: List<CanonicalEdge>): FamilyEdgeRole {
        val forwardRoles = edges.filter { it.ownerId == fromHeroId }.map { it.role }.toSet()
        return when {
            forwardRoles.size == 1 -> forwardRoles.single()
            else -> FamilyEdgeRole.SIBLING
        }
    }

    private fun buildExplicitSiblingStep(
        fromHeroId: String,
        toHeroId: String,
        edges: List<CanonicalEdge>,
    ): FamilyPathStep {
        val steps = edges.sortedWith(canonicalEdgeOrder).map { edge ->
            FamilyEvidenceStep(
                ownerId = edge.ownerId,
                targetId = edge.targetId,
                source = edge.source,
                slot = edge.slot,
                role = edge.role,
                direction = if (edge.ownerId == fromHeroId) {
                    FamilyEvidenceDirection.FORWARD
                } else {
                    FamilyEvidenceDirection.REVERSE
                },
                observedDay = edge.observedDay,
                effectiveDay = null,
                unknownCode = edge.unknownCode,
            )
        }
        return FamilyPathStep(
            fromHeroId = fromHeroId,
            toHeroId = toHeroId,
            relation = FamilyPathStepRelation.EXPLICIT_SIBLING,
            parentalRole = ParentalRole.UNSPECIFIED,
            evidence = steps,
        )
    }

    private fun findConnectedHeroes(
        seeds: Set<String>,
        parentClaims: List<ParentClaim>,
        siblingClaims: List<CanonicalEdge>,
    ): Set<String> {
        val adjacency = linkedMapOf<String, MutableSet<String>>()
        for (claim in parentClaims) {
            adjacency.getOrPut(claim.childId) { linkedSetOf() }.add(claim.parentId)
            adjacency.getOrPut(claim.parentId) { linkedSetOf() }.add(claim.childId)
        }
        for (edge in siblingClaims) {
            adjacency.getOrPut(edge.ownerId) { linkedSetOf() }.add(edge.targetId)
            adjacency.getOrPut(edge.targetId) { linkedSetOf() }.add(edge.ownerId)
        }
        val visited = linkedSetOf<String>()
        val queue = ArrayDeque<String>()
        for (seed in seeds) {
            if (visited.add(seed)) queue.add(seed)
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (next in adjacency[current].orEmpty()) {
                if (visited.add(next)) queue.add(next)
            }
        }
        return visited
    }

    /** Tarjan SCC: returns every `(childId, parentId)` edge whose endpoints lie in the same SCC of size > 1. */
    private fun findCycleParentPairs(claims: List<ParentClaim>): Set<ChildParentPair> {
        val adjacency = linkedMapOf<String, MutableSet<String>>()
        val nodes = linkedSetOf<String>()
        for (claim in claims) {
            nodes += claim.childId
            nodes += claim.parentId
            adjacency.getOrPut(claim.childId) { linkedSetOf() }.add(claim.parentId)
        }

        var nextIndex = 0
        val index = hashMapOf<String, Int>()
        val lowlink = hashMapOf<String, Int>()
        val onStack = hashSetOf<String>()
        val stack = ArrayDeque<String>()
        val componentOf = hashMapOf<String, Int>()
        val componentSize = hashMapOf<Int, Int>()
        var nextComponent = 0

        fun strongConnect(node: String) {
            index[node] = nextIndex
            lowlink[node] = nextIndex
            nextIndex++
            stack.addLast(node)
            onStack += node

            for (neighbor in adjacency[node].orEmpty().sorted()) {
                if (neighbor !in index) {
                    strongConnect(neighbor)
                    lowlink[node] = minOf(lowlink.getValue(node), lowlink.getValue(neighbor))
                } else if (neighbor in onStack) {
                    lowlink[node] = minOf(lowlink.getValue(node), index.getValue(neighbor))
                }
            }

            if (lowlink[node] == index[node]) {
                val cid = nextComponent++
                var count = 0
                while (true) {
                    val member = stack.removeLast()
                    onStack -= member
                    componentOf[member] = cid
                    count++
                    if (member == node) break
                }
                componentSize[cid] = count
            }
        }

        for (node in nodes.sorted()) {
            if (node !in index) strongConnect(node)
        }

        return claims.asSequence()
            .filter { claim ->
                val c1 = componentOf[claim.childId]
                val c2 = componentOf[claim.parentId]
                c1 != null && c1 == c2 && (componentSize[c1] ?: 0) > 1
            }
            .map { ChildParentPair(it.childId, it.parentId) }
            .toSet()
    }

    private data class ChildParentPair(val childId: String, val parentId: String)

    internal data class ParentClaim(
        val childId: String,
        val parentId: String,
        val parentalRole: ParentalRole,
        val edge: CanonicalEdge,
    )

    internal data class CleanParentLink(
        val childId: String,
        val parentId: String,
        val parentalRole: ParentalRole,
        val claims: List<ParentClaim>,
    ) {
        fun toChildToParentStep(): FamilyPathStep = FamilyPathStep(
            fromHeroId = childId,
            toHeroId = parentId,
            relation = FamilyPathStepRelation.PARENT,
            parentalRole = parentalRole,
            evidence = claims.map { claim ->
                FamilyEvidenceStep(
                    ownerId = claim.edge.ownerId,
                    targetId = claim.edge.targetId,
                    source = claim.edge.source,
                    slot = claim.edge.slot,
                    role = claim.edge.role,
                    // child -> FATHER/MOTHER -> parent is FORWARD; parent -> CHILD -> child is REVERSE.
                    direction = if (claim.edge.role == FamilyEdgeRole.CHILD) {
                        FamilyEvidenceDirection.REVERSE
                    } else {
                        FamilyEvidenceDirection.FORWARD
                    },
                    observedDay = claim.edge.observedDay,
                    effectiveDay = null,
                    unknownCode = claim.edge.unknownCode,
                )
            },
        )

        fun toParentToChildStep(): FamilyPathStep = FamilyPathStep(
            fromHeroId = parentId,
            toHeroId = childId,
            relation = FamilyPathStepRelation.CHILD,
            parentalRole = parentalRole,
            evidence = claims.map { claim ->
                FamilyEvidenceStep(
                    ownerId = claim.edge.ownerId,
                    targetId = claim.edge.targetId,
                    source = claim.edge.source,
                    slot = claim.edge.slot,
                    role = claim.edge.role,
                    // parent -> CHILD -> child is FORWARD; child -> FATHER/MOTHER -> parent is REVERSE.
                    direction = if (claim.edge.role == FamilyEdgeRole.CHILD) {
                        FamilyEvidenceDirection.FORWARD
                    } else {
                        FamilyEvidenceDirection.REVERSE
                    },
                    observedDay = claim.edge.observedDay,
                    effectiveDay = null,
                    unknownCode = claim.edge.unknownCode,
                )
            },
        )
    }

    internal data class CanonicalEdge(
        val ownerId: String,
        val targetId: String,
        val source: FamilyEvidenceSource,
        val slot: FamilyEvidenceSlot,
        val role: FamilyEdgeRole,
        val observedDay: Int,
        val unknownCode: Int?,
    ) : Comparable<CanonicalEdge> {
        fun asObservation() = FamilyEvidenceStep(
            ownerId, targetId, source, slot, role, FamilyEvidenceDirection.FORWARD, observedDay,
            unknownCode = unknownCode,
        )

        override fun compareTo(other: CanonicalEdge): Int = canonicalEdgeOrder.compare(this, other)

        companion object {
            fun from(entity: FamilyEvidenceEdgeEntity) = CanonicalEdge(
                ownerId = entity.ownerId,
                targetId = entity.targetId,
                source = entity.source,
                slot = entity.slot,
                role = entity.role,
                observedDay = entity.observedDay,
                unknownCode = entity.unknownCode,
            )
        }
    }

    private val canonicalEdgeOrder: Comparator<CanonicalEdge> = compareBy(
        { it.ownerId },
        { it.targetId },
        { it.source.name },
        { it.slot.name },
        { it.role.name },
        { it.observedDay },
        { it.unknownCode ?: Int.MIN_VALUE },
    )

    private val kinshipPathOrder: Comparator<FamilyKinshipPath> = compareBy(
        { it.kind.name },
        { it.lineage.name },
        { it.steps.joinToString("->") { step -> "${step.fromHeroId}:${step.relation.name}:${step.toHeroId}" } },
    )

    private fun ParentalRole.toLineage(): KinshipLineage = when (this) {
        ParentalRole.FATHER -> KinshipLineage.PATERNAL
        ParentalRole.MOTHER -> KinshipLineage.MATERNAL
        ParentalRole.UNSPECIFIED -> KinshipLineage.UNSPECIFIED
    }
}

/** Loads non-reverted edges and latest coverage at [day] and resolves kinship paths between [heroAId] and [heroBId]. */
suspend fun FamilyEvidenceDao.explainKinship(
    campaignKey: String,
    heroAId: String,
    heroBId: String,
    day: Int,
): FamilyKinshipExplanation {
    val snapshot = snapshotAt(campaignKey, day)
    return FamilyKinshipResolver.resolve(
        campaignKey, heroAId, heroBId, day, snapshot.edges, snapshot.coverage,
    )
}
