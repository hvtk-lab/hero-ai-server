package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationType
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.Relationship

/** Reads current native and simulated ties without consuming random draws or changing the monthly working set. */
internal object MilestoneEligibility {
    private val bloodRelationTypes = setOf(
        RelationType.FATHER,
        RelationType.MOTHER,
        RelationType.CHILDREN,
        RelationType.BROTHER,
        RelationType.SISTER,
    )

    fun isMajorEventEligibleStage(type: RelationType): Boolean =
        FriendshipStages.isMutableFriendshipStage(type) || type == RelationType.LOVER

    fun areBloodRelatives(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        relationType: RelationType,
    ): Boolean {
        if (relationType in bloodRelationTypes) return true
        if (heroA.nativeRelations[heroB.heroId] in bloodRelationTypes) return true
        if (heroB.nativeRelations[heroA.heroId] in bloodRelationTypes) return true
        return false
    }

    fun areAlreadyNativeSwornOrSpouse(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        playerHeroId: HeroId?,
    ): Boolean {
        val aToB = heroA.nativeRelations[heroB.heroId]
        val bToA = heroB.nativeRelations[heroA.heroId]
        if (aToB == RelationType.SWORN_BOND ||
            aToB == RelationType.SPOUSE ||
            bToA == RelationType.SWORN_BOND ||
            bToA == RelationType.SPOUSE
        ) {
            return true
        }
        val partner = getPlayerNpcPartner(heroA, heroB, playerHeroId) ?: return false
        return partner.playerRelation == RelationType.SWORN_BOND ||
            partner.playerRelation == RelationType.SPOUSE
    }

    fun isNativeLover(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        playerHeroId: HeroId?,
    ): Boolean {
        if (heroA.nativeRelations[heroB.heroId] == RelationType.LOVER ||
            heroB.nativeRelations[heroA.heroId] == RelationType.LOVER
        ) {
            return true
        }
        return getPlayerNpcPartner(heroA, heroB, playerHeroId)?.playerRelation == RelationType.LOVER
    }

    fun partnersAvailable(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        playerHeroId: HeroId?,
        working: Map<HeroPair, Relationship>,
    ): Boolean {
        // A native lover whose bond has not synced to LOVER yet must not be
        // re-confessed; a synced LOVER may still advance to marriage.
        val pairType = working.values.firstOrNull { rel ->
            (rel.pair.heroA == heroA.heroId && rel.pair.heroB == heroB.heroId) ||
                (rel.pair.heroA == heroB.heroId && rel.pair.heroB == heroA.heroId)
        }?.type
        val nativeLoverUnsynced = pairType != RelationType.LOVER &&
            isNativeLover(heroA, heroB, playerHeroId)
        val npc = getPlayerNpcPartner(heroA, heroB, playerHeroId)
        if (npc != null && playerHeroId != null) {
            // Player proposals restrict the NPC's other partners only.
            return !nativeLoverUnsynced &&
                !isMarriedNativelyOrLocally(npc, working) &&
                npc.playerRelation != RelationType.SPOUSE &&
                !hasOtherRomancePartner(npc.heroId, playerHeroId, working)
        }
        return !nativeLoverUnsynced &&
            !isMarriedNativelyOrLocally(heroA, working) &&
            !isMarriedNativelyOrLocally(heroB, working) &&
            !isPlayerRomancePartner(heroA) && !isPlayerRomancePartner(heroB) &&
            !hasOtherRomancePartner(heroA.heroId, heroB.heroId, working) &&
            !hasOtherRomancePartner(heroB.heroId, heroA.heroId, working)
    }

    private fun isMarriedNativelyOrLocally(
        hero: HeroSnapshot,
        working: Map<HeroPair, Relationship>,
    ): Boolean {
        if (hero.nativeRelations.values.any { it == RelationType.SPOUSE }) return true
        return working.values.any {
            it.type == RelationType.SPOUSE && (it.pair.heroA == hero.heroId || it.pair.heroB == hero.heroId)
        }
    }

    private fun isPlayerRomancePartner(hero: HeroSnapshot): Boolean =
        hero.playerRelation == RelationType.LOVER || hero.playerRelation == RelationType.SPOUSE

    private fun hasOtherRomancePartner(
        heroId: HeroId,
        excludePartnerId: HeroId,
        working: Map<HeroPair, Relationship>,
    ): Boolean = working.values.any { rel ->
        (rel.type == RelationType.LOVER || rel.type == RelationType.SPOUSE) &&
            ((rel.pair.heroA == heroId && rel.pair.heroB != excludePartnerId) ||
                (rel.pair.heroB == heroId && rel.pair.heroA != excludePartnerId))
    }

    fun hasSwornSlot(
        hero: HeroSnapshot,
        working: Map<HeroPair, Relationship>,
        playerHeroId: HeroId?,
        limit: Int,
    ): Boolean = hero.heroId == playerHeroId || countTotalSwornSiblings(hero, working, playerHeroId) < limit

    private fun countTotalSwornSiblings(
        hero: HeroSnapshot,
        working: Map<HeroPair, Relationship>,
        playerHeroId: HeroId?,
    ): Int {
        val swornPartnerIds = hashSetOf<HeroId>()
        for ((otherId, relType) in hero.nativeRelations) {
            if (relType == RelationType.SWORN_BOND && otherId != hero.heroId) {
                swornPartnerIds += otherId
            }
        }
        if (playerHeroId != null &&
            hero.heroId != playerHeroId &&
            hero.playerRelation == RelationType.SWORN_BOND
        ) {
            swornPartnerIds += playerHeroId
        }
        for (rel in working.values) {
            if (rel.type != RelationType.SWORN_BOND) continue
            when {
                rel.pair.heroA == hero.heroId -> swornPartnerIds += rel.pair.heroB
                rel.pair.heroB == hero.heroId -> swornPartnerIds += rel.pair.heroA
            }
        }
        return swornPartnerIds.size
    }

    fun getPlayerNpcPartner(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        playerHeroId: HeroId?,
    ): HeroSnapshot? {
        if (playerHeroId == null) return null
        return when {
            heroA.heroId == playerHeroId && heroB.heroId != playerHeroId -> heroB
            heroB.heroId == playerHeroId && heroA.heroId != playerHeroId -> heroA
            else -> null
        }
    }

    fun effectivePoints(
        relationship: Relationship,
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        playerHeroId: HeroId?,
    ): Int {
        val partner = getPlayerNpcPartner(heroA, heroB, playerHeroId) ?: return relationship.metrics.total
        return maxOf(relationship.metrics.total, partner.nativePlayerMetrics.total)
    }
}
