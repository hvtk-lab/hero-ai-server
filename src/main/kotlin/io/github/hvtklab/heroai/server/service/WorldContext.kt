package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.server.domain.social.model.DatedOrganizationAffiliation
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipExplanation
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationScope
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.entity.BondEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity

internal interface WorldContext {
    fun relationship(selected: HeroId, partner: HeroId): PairRelationship
}

internal data class DirectedRelationshipScore(
    val metrics: RelationMetrics,
    val stage: RelationStage,
    val level: RelationLevel,
    val observedDay: Int,
)

internal data class PairRelationship(
    val selected: HeroDirectoryEntry?,
    val partner: HeroDirectoryEntry?,
    val family: FamilyKinshipExplanation?,
    val episodes: List<SocialBondEntity>,
    val activeBonds: List<BondType>,
    val nativeBonds: List<BondEvidenceEdgeEntity>,
    val score: DirectedRelationshipScore?,
)

/** A participant-scoped view over already-loaded rows. Pair results never outlive the read transaction. */
internal class SnapshotWorldContext(
    val evidence: WorldEvidence,
    val directory: Map<String, HeroDirectoryEntry>,
    relationships: List<RelationshipEntity>,
    socialBonds: List<SocialBondEntity>,
    observations: List<BondEvidenceEdgeEntity>,
    val bondEvidenceAvailable: Boolean = true,
) : WorldContext {
    val identities = evidence.identities

    private val relationshipsByPair = if (relationships.isEmpty()) {
        emptyMap()
    } else {
        relationships.filter { it.heroAId != it.heroBId }
            .associateBy { HeroPair.of(HeroId(it.heroAId), HeroId(it.heroBId)) }
    }
    private val bondsByPair = if (socialBonds.isEmpty()) {
        emptyMap()
    } else {
        socialBonds.asSequence()
            .filterNot { it.isReverted }
            .mapNotNull { ep ->
                val a = identities.canonicalId(ep.heroAId)
                val b = identities.canonicalId(ep.heroBId)
                if (a == b) null else {
                    val pair = HeroPair.of(HeroId(a), HeroId(b))
                    val normalized = if (pair.heroA.value == ep.heroAId && pair.heroB.value == ep.heroBId) {
                        ep
                    } else {
                        ep.copy(heroAId = pair.heroA.value, heroBId = pair.heroB.value)
                    }
                    pair to normalized
                }
            }
            .groupBy({ it.first }, { it.second })
    }
    private val observedByPair by lazy(LazyThreadSafetyMode.NONE) {
        if (observations.isEmpty()) {
            emptyMap()
        } else {
            observations.asSequence()
                .mapNotNull { edge ->
                    val owner = identities.canonicalId(edge.ownerId)
                    val target = identities.canonicalId(edge.targetId)
                    if (owner == target) null else {
                        val normalized = if (owner == edge.ownerId && target == edge.targetId) edge else edge.copy(ownerId = owner, targetId = target)
                        HeroPair.of(HeroId(owner), HeroId(target)) to normalized
                    }
                }
                .groupBy({ it.first }, { it.second })
        }
    }
    private val memo = hashMapOf<Pair<HeroId, HeroId>, PairRelationship>()
    var pairHits: Int = 0
        private set
    val pairMisses: Int get() = memo.size

    fun storedPartners(selected: HeroId): Set<String> = buildSet {
        val canonicalSelected = identities.canonicalId(selected)
        for ((pair, relationship) in relationshipsByPair) {
            // Neutral scores are available to any row selected by structural evidence.
            if (relationship.canIdentifyPartner()) pair.otherParticipant(canonicalSelected)?.let { add(identities.canonicalId(it.value)) }
        }
        for ((pair, episodes) in bondsByPair) {
            if (episodes.any { it.status == SocialBondStatus.ACTIVE }) pair.otherParticipant(canonicalSelected)?.let { add(it.value) }
        }
    }

    override fun relationship(selected: HeroId, partner: HeroId): PairRelationship {
        val canonicalSelected = identities.canonicalId(selected)
        val canonicalPartner = identities.canonicalId(partner)
        val direction = canonicalSelected to canonicalPartner
        memo[direction]?.let {
            pairHits++
            return it
        }
        return readPair(canonicalSelected, canonicalPartner).also { memo[direction] = it }
    }

    fun hasKnownRelationship(selected: HeroId, partner: HeroId): Boolean {
        val canonicalSelected = identities.canonicalId(selected)
        val canonicalPartner = identities.canonicalId(partner)
        if (canonicalSelected == canonicalPartner) return false
        val pair = HeroPair.of(canonicalSelected, canonicalPartner)
        return bondsByPair[pair].orEmpty().any { it.status == SocialBondStatus.ACTIVE } ||
            relationshipsByPair[pair]?.canIdentifyPartner() == true
    }

    private fun readPair(selected: HeroId, partner: HeroId): PairRelationship {
        val pair = HeroPair.of(selected, partner)
        val episodes = bondsByPair[pair].orEmpty()
        val bonds = episodes.asSequence().filter { it.status == SocialBondStatus.ACTIVE }
            .map { it.bondType }.distinct().sortedBy { displayBondRank(it) }.toList()
        val family = evidence.family?.explain(selected.value, partner.value)
        val relationship = relationshipsByPair[pair]
        val score = relationship?.let { stored ->
            val reverse = selected.value == stored.heroBId
            val metrics = if (reverse) {
                RelationMetrics(stored.favorBToA, stored.respectBToA, stored.gratitudeBToA, stored.approvalBToA)
            } else {
                RelationMetrics(stored.favor, stored.respect, stored.gratitude, stored.approval)
            }
            val stage = if (reverse) stored.stageBToA else stored.stageAToB
            val points = metrics.total
            val cap = points >= FriendshipStages.LEGENDARY_BOND_THRESHOLD && bonds.isEmpty() &&
                family != null && evidence.family.hasConfirmedKinship(family)
            DirectedRelationshipScore(
                metrics, stage, FriendshipStages.levelForPoints(points, stage, bonds.firstOrNull(), cap),
                stored.gameDay,
            )
        }
        return PairRelationship(
            selected = directory[selected.value],
            partner = directory[partner.value],
            family = family,
            episodes = episodes,
            activeBonds = bonds,
            nativeBonds = observedByPair[pair].orEmpty(),
            score = score,
        )
    }

    private fun HeroPair.otherParticipant(hero: HeroId): HeroId? = when (hero) {
        heroA -> heroB
        heroB -> heroA
        else -> null
    }

    private fun RelationshipEntity.canIdentifyPartner(): Boolean =
        stageAToB != RelationStage.NONE || stageBToA != RelationStage.NONE ||
            totalRelationPoints !in neutralScoreRange || totalRelationPointsBToA !in neutralScoreRange

    private val neutralScoreRange = (FriendshipStages.AT_ODDS_THRESHOLD + 1) until FriendshipStages.ACQUAINTANCE_THRESHOLD

    private fun displayBondRank(bond: BondType): Int = when (bond) {
        BondType.SPOUSE -> 0
        BondType.LOVER -> 1
        BondType.BELOVED -> 2
        BondType.SWORN_BOND -> 3
    }
}
