package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationPath
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.RelationType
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
        FriendshipStages.isMutableFriendshipStage(type) || type == RelationType.BELOVED || type == RelationType.LOVER

    fun areBloodRelatives(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        relationType: RelationType,
    ): Boolean {
        if (relationType in bloodRelationTypes) return true
        if (heroA.nativeSocial?.specialRelations?.get(heroB.heroId)?.isBloodRelative == true) return true
        if (heroB.nativeSocial?.specialRelations?.get(heroA.heroId)?.isBloodRelative == true) return true
        return false
    }

    fun areAlreadyNativeSwornOrSpouse(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        playerHeroId: HeroId?,
    ): Boolean {
        val aToB = heroA.nativeSocial?.specialRelations?.get(heroB.heroId)
        val bToA = heroB.nativeSocial?.specialRelations?.get(heroA.heroId)
        if (aToB == SpecialRelationType.SWORN_BOND ||
            aToB == SpecialRelationType.SPOUSE ||
            bToA == SpecialRelationType.SWORN_BOND ||
            bToA == SpecialRelationType.SPOUSE
        ) {
            return true
        }
        val partner = getPlayerNpcPartner(heroA, heroB, playerHeroId) ?: return false
        val stage = partner.nativeSocial?.playerRelationship?.stage?.stage
        return stage?.path == RelationPath.SWORN_BROTHERHOOD ||
            stage == RelationStage.COUPLE ||
            stage == RelationStage.SOULMATE ||
            stage == RelationStage.LOVE_UNTIL_DEATH
    }

    fun isNativeLover(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        playerHeroId: HeroId?,
    ): Boolean {
        val aToB = heroA.nativeSocial?.specialRelations?.get(heroB.heroId)
        val bToA = heroB.nativeSocial?.specialRelations?.get(heroA.heroId)
        if (aToB == SpecialRelationType.BELOVED || aToB == SpecialRelationType.LOVER ||
            bToA == SpecialRelationType.BELOVED || bToA == SpecialRelationType.LOVER
        ) {
            return true
        }
        val stage = getPlayerNpcPartner(heroA, heroB, playerHeroId)?.nativeSocial?.playerRelationship?.stage?.stage
        return stage == RelationStage.GIRLFRIEND || stage == RelationStage.LOVER
    }

    fun partnersAvailable(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        playerHeroId: HeroId?,
        working: Map<HeroPair, Relationship>,
        liveHeroIds: Set<HeroId>? = null,
    ): Boolean {
        val pairType = working.values.firstOrNull { rel ->
            (rel.pair.heroA == heroA.heroId && rel.pair.heroB == heroB.heroId) ||
                (rel.pair.heroA == heroB.heroId && rel.pair.heroB == heroA.heroId)
        }?.type
        val nativeLoverUnsynced = pairType != RelationType.LOVER && pairType != RelationType.BELOVED &&
            isNativeLover(heroA, heroB, playerHeroId)
        val npc = getPlayerNpcPartner(heroA, heroB, playerHeroId)
        if (npc != null && playerHeroId != null) {
            // Player proposals restrict the NPC's other living partners only.
            return !nativeLoverUnsynced &&
                !isMarriedNativelyOrLocally(npc, working, liveHeroIds) &&
                !isPlayerSpouse(npc, playerHeroId) &&
                !hasOtherRomancePartner(npc.heroId, playerHeroId, working, liveHeroIds)
        }
        return !nativeLoverUnsynced &&
            !isMarriedNativelyOrLocally(heroA, working, liveHeroIds) &&
            !isMarriedNativelyOrLocally(heroB, working, liveHeroIds) &&
            !isPlayerRomancePartner(heroA, playerHeroId) && !isPlayerRomancePartner(heroB, playerHeroId) &&
            !hasOtherRomancePartner(heroA.heroId, heroB.heroId, working, liveHeroIds) &&
            !hasOtherRomancePartner(heroB.heroId, heroA.heroId, working, liveHeroIds)
    }

    private fun isMarriedNativelyOrLocally(
        hero: HeroSnapshot,
        working: Map<HeroPair, Relationship>,
        liveHeroIds: Set<HeroId>?,
    ): Boolean {
        if (hero.nativeSocial?.specialRelations?.entries?.any { (partnerId, role) ->
                role == SpecialRelationType.SPOUSE && (liveHeroIds == null || partnerId in liveHeroIds)
            } == true
        ) {
            return true
        }
        return working.values.any { rel ->
            if (rel.type != RelationType.SPOUSE) return@any false
            val otherId = when (hero.heroId) {
                rel.pair.heroA -> rel.pair.heroB
                rel.pair.heroB -> rel.pair.heroA
                else -> return@any false
            }
            liveHeroIds == null || otherId in liveHeroIds
        }
    }

    private fun isPlayerSpouse(hero: HeroSnapshot, playerHeroId: HeroId): Boolean {
        if (hero.nativeSocial?.specialRelations?.get(playerHeroId) == SpecialRelationType.SPOUSE) return true
        val stage = hero.nativeSocial?.playerRelationship?.stage?.stage
        return stage == RelationStage.COUPLE || stage == RelationStage.SOULMATE || stage == RelationStage.LOVE_UNTIL_DEATH
    }

    private fun isPlayerRomancePartner(hero: HeroSnapshot, playerHeroId: HeroId?): Boolean {
        if (playerHeroId != null && hero.nativeSocial?.specialRelations?.get(playerHeroId)?.isRomantic == true) return true
        return hero.nativeSocial?.playerRelationship?.stage?.stage?.path == RelationPath.ROMANCE
    }

    private fun hasOtherRomancePartner(
        heroId: HeroId,
        excludePartnerId: HeroId,
        working: Map<HeroPair, Relationship>,
        liveHeroIds: Set<HeroId>?,
    ): Boolean = working.values.any { rel ->
        if (rel.type != RelationType.BELOVED &&
            rel.type != RelationType.LOVER &&
            rel.type != RelationType.SPOUSE
        ) {
            return@any false
        }
        val otherId = when {
            rel.pair.heroA == heroId && rel.pair.heroB != excludePartnerId -> rel.pair.heroB
            rel.pair.heroB == heroId && rel.pair.heroA != excludePartnerId -> rel.pair.heroA
            else -> return@any false
        }
        liveHeroIds == null || otherId in liveHeroIds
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
        hero.nativeSocial?.specialRelations?.forEach { (otherId, role) ->
            if (role == SpecialRelationType.SWORN_BOND && otherId != hero.heroId) {
                swornPartnerIds += otherId
            }
        }
        if (playerHeroId != null &&
            hero.heroId != playerHeroId &&
            hero.nativeSocial?.playerRelationship?.stage?.stage?.path == RelationPath.SWORN_BROTHERHOOD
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
        val nativeTotal = partner.nativeSocial?.playerRelationship?.total ?: partner.nativePlayerMetrics.total
        return maxOf(relationship.metrics.total, nativeTotal)
    }
}
