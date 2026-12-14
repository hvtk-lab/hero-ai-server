package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.feature.friendship.FriendshipStageUpdater
import io.github.hvtklab.heroai.server.domain.social.model.Relationship

/** Reads current native and simulated ties without consuming random draws or changing the monthly working set. */
internal object MilestoneEligibility {
    private val bloodRelationTypes = setOf(
        HeroRelationType.PARENT,
        HeroRelationType.CHILD,
        HeroRelationType.SIBLING,
    )

    fun isMajorEventEligibleStage(type: HeroRelationType): Boolean =
        FriendshipStageUpdater.isMutableFriendshipStage(type) || type == HeroRelationType.LOVER

    fun areBloodRelatives(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        relationType: HeroRelationType,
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
        if (aToB == HeroRelationType.SWORN_SIBLING ||
            aToB == HeroRelationType.SPOUSE ||
            bToA == HeroRelationType.SWORN_SIBLING ||
            bToA == HeroRelationType.SPOUSE
        ) {
            return true
        }
        val partner = getPlayerNpcPartner(heroA, heroB, playerHeroId) ?: return false
        return partner.playerRelation == HeroRelationType.SWORN_SIBLING ||
            partner.playerRelation == HeroRelationType.SPOUSE
    }

    fun partnersAvailable(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        playerHeroId: HeroId?,
        working: Map<HeroPair, Relationship>,
    ): Boolean {
        val npc = getPlayerNpcPartner(heroA, heroB, playerHeroId)
        if (npc != null && playerHeroId != null) {
            // Player proposals restrict the NPC's other partners only.
            return !isMarriedNativelyOrLocally(npc, working) &&
                npc.playerRelation != HeroRelationType.SPOUSE &&
                !hasOtherRomancePartner(npc.heroId, playerHeroId, working)
        }
        return !isMarriedNativelyOrLocally(heroA, working) &&
            !isMarriedNativelyOrLocally(heroB, working) &&
            !isPlayerRomancePartner(heroA) && !isPlayerRomancePartner(heroB) &&
            !hasOtherRomancePartner(heroA.heroId, heroB.heroId, working) &&
            !hasOtherRomancePartner(heroB.heroId, heroA.heroId, working)
    }

    private fun isMarriedNativelyOrLocally(
        hero: HeroSnapshot,
        working: Map<HeroPair, Relationship>,
    ): Boolean {
        if (hero.nativeRelations.values.any { it == HeroRelationType.SPOUSE }) return true
        return working.values.any {
            it.type == HeroRelationType.SPOUSE && (it.pair.heroA == hero.heroId || it.pair.heroB == hero.heroId)
        }
    }

    private fun isPlayerRomancePartner(hero: HeroSnapshot): Boolean =
        hero.playerRelation == HeroRelationType.LOVER || hero.playerRelation == HeroRelationType.SPOUSE

    private fun hasOtherRomancePartner(
        heroId: HeroId,
        excludePartnerId: HeroId,
        working: Map<HeroPair, Relationship>,
    ): Boolean = working.values.any { rel ->
        (rel.type == HeroRelationType.LOVER || rel.type == HeroRelationType.SPOUSE) &&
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
            if (relType == HeroRelationType.SWORN_SIBLING && otherId != hero.heroId) {
                swornPartnerIds += otherId
            }
        }
        if (playerHeroId != null &&
            hero.heroId != playerHeroId &&
            hero.playerRelation == HeroRelationType.SWORN_SIBLING
        ) {
            swornPartnerIds += playerHeroId
        }
        for (rel in working.values) {
            if (rel.type != HeroRelationType.SWORN_SIBLING) continue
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
