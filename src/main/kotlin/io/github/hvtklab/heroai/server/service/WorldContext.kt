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
import io.github.hvtklab.heroai.server.infra.database.dao.BondEvidenceSnapshot
import io.github.hvtklab.heroai.server.infra.database.entity.BondEvidenceCoverageEntity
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
    val nativeCoverage: List<BondEvidenceCoverageEntity>,
    val score: DirectedRelationshipScore?,
    val selectedAffiliations: List<DatedOrganizationAffiliation>,
    val partnerAffiliations: List<DatedOrganizationAffiliation>,
) {
    fun sharedClanIds(source: OrganizationEvidenceSource): Set<String> {
        fun clans(affiliations: List<DatedOrganizationAffiliation>) = affiliations.asSequence()
            .filter { it.organizationScope == OrganizationScope.CLAN && it.source == source }
            .map { it.organizationId }
            .toSet()
        return clans(selectedAffiliations) intersect clans(partnerAffiliations)
    }
}

/** A participant-scoped view over already-loaded rows. Pair results never outlive the read transaction. */
internal class SnapshotWorldContext(
    val evidence: WorldEvidence,
    val directory: Map<String, HeroDirectoryEntry>,
    relationships: List<RelationshipEntity>,
    socialBonds: List<SocialBondEntity>,
    observations: BondEvidenceSnapshot?,
    val bondEvidenceAvailable: Boolean = true,
) : WorldContext {
    private val relationshipsByPair = relationships.filter { it.heroAId != it.heroBId }
        .associateBy { HeroPair.of(HeroId(it.heroAId), HeroId(it.heroBId)) }
    private val bondsByPair = socialBonds.filterNot { it.isReverted }.groupBy { HeroPair.of(HeroId(it.heroAId), HeroId(it.heroBId)) }
    private val observedByPair = observations?.edges.orEmpty().filter { it.ownerId != it.targetId }
        .groupBy { HeroPair.of(HeroId(it.ownerId), HeroId(it.targetId)) }
    private val coverageByOwner = observations?.coverage.orEmpty().groupBy { it.ownerId }
    private val affiliationByHero by lazy(LazyThreadSafetyMode.NONE) {
        evidence.organizations?.affiliations.orEmpty().groupBy { it.heroId }
    }
    private val memo = hashMapOf<Pair<HeroId, HeroId>, PairRelationship>()
    var pairHits: Int = 0
        private set
    val pairMisses: Int get() = memo.size

    fun storedPartners(selected: HeroId): Set<String> = buildSet {
        for ((pair, relationship) in relationshipsByPair) {
            // Neutral scores are available to any row selected by structural evidence.
            if (relationship.canIdentifyPartner()) pair.otherParticipant(selected)?.let { add(it.value) }
        }
        for ((pair, episodes) in bondsByPair) {
            if (episodes.any { it.status == SocialBondStatus.ACTIVE }) pair.otherParticipant(selected)?.let { add(it.value) }
        }
    }

    override fun relationship(selected: HeroId, partner: HeroId): PairRelationship {
        val direction = selected to partner
        memo[direction]?.let {
            pairHits++
            return it
        }
        return readPair(selected, partner).also { memo[direction] = it }
    }

    fun hasKnownRelationship(selected: HeroId, partner: HeroId): Boolean {
        val pair = HeroPair.of(selected, partner)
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
            nativeCoverage = coverageByOwner[selected.value].orEmpty() + coverageByOwner[partner.value].orEmpty(),
            score = score,
            selectedAffiliations = affiliationByHero[selected.value].orEmpty(),
            partnerAffiliations = affiliationByHero[partner.value].orEmpty(),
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
