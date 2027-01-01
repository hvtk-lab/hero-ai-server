package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationPath
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.isPresent
import io.github.hvtklab.heroai.server.domain.social.model.observeRomanceToward

/** Reads current native (`nativeSocial.bonds` + player stage) and simulated bond ties (`#81`, B02/B05). */
internal object MilestoneEligibility {
    fun isMajorEventEligibleStage(bond: BondType?): Boolean =
        FriendshipStages.isMutableFriendshipStage(bond) ||
            bond == BondType.BELOVED ||
            bond == BondType.LOVER

    fun areAlreadyNativeSwornOrSpouse(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        playerHeroId: HeroId?,
    ): Boolean {
        val bondsA = heroA.nativeSocial?.bonds
        val bondsB = heroB.nativeSocial?.bonds
        if (bondsA?.sworn?.contains(heroB.heroId) == true ||
            bondsA?.spouse?.contains(heroB.heroId) == true ||
            bondsB?.sworn?.contains(heroA.heroId) == true ||
            bondsB?.spouse?.contains(heroA.heroId) == true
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
        if (heroA.nativeSocial?.bonds.observeRomanceToward(heroB.heroId).isPresent ||
            heroB.nativeSocial?.bonds.observeRomanceToward(heroA.heroId).isPresent
        ) {
            return true
        }
        val stage = getPlayerNpcPartner(heroA, heroB, playerHeroId)?.nativeSocial?.playerRelationship?.stage?.stage
        return stage == RelationStage.GIRLFRIEND || stage == RelationStage.LOVER
    }

    /**
     * Builds a bidirectional index of native romantic partners without confirmed death (`spouse`, classified `romance`,
     * and `unclassifiedRomance`) per hero once per monthly round (`#81`, R1a/D22).
     */
    fun indexNativeRomancePartners(
        heroes: List<HeroSnapshot>,
        deceasedHeroIds: Set<HeroId> = emptySet(),
    ): Map<HeroId, Set<HeroId>> = indexRomancePartners(sequence {
        for (hero in heroes) {
            val bonds = hero.nativeSocial?.bonds ?: continue
            for (partner in bonds.spouse.orEmpty()) yield(hero.heroId to partner)
            for (partner in bonds.romance.orEmpty().keys) yield(hero.heroId to partner)
            for (partner in bonds.unclassifiedRomance.orEmpty()) yield(hero.heroId to partner)
        }
    }, deceasedHeroIds)

    internal fun indexRomancePartners(
        pairs: Sequence<Pair<HeroId, HeroId>>,
        deceasedHeroIds: Set<HeroId> = emptySet(),
    ): Map<HeroId, Set<HeroId>> {
        val index = linkedMapOf<HeroId, MutableSet<HeroId>>()
        for ((a, b) in pairs) {
            if (a == b || a in deceasedHeroIds || b in deceasedHeroIds) continue
            index.getOrPut(a) { linkedSetOf() }.add(b)
            index.getOrPut(b) { linkedSetOf() }.add(a)
        }
        return index
    }

    fun partnersAvailable(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        playerHeroId: HeroId?,
        working: Map<HeroPair, Relationship>,
        deceasedHeroIds: Set<HeroId> = emptySet(),
        nativeRomancePartnersByHero: Map<HeroId, Set<HeroId>> = indexNativeRomancePartners(listOf(heroA, heroB), deceasedHeroIds),
    ): Boolean {
        val pairBond = working[HeroPair.of(heroA.heroId, heroB.heroId)]?.bond
        val nativeLoverUnsynced = pairBond != BondType.LOVER &&
            pairBond != BondType.BELOVED &&
            isNativeLover(heroA, heroB, playerHeroId)
        val npc = getPlayerNpcPartner(heroA, heroB, playerHeroId)
        if (npc != null && playerHeroId != null) {
            return !nativeLoverUnsynced &&
                !isMarriedNativelyOrLocally(npc, working, deceasedHeroIds) &&
                !isPlayerSpouse(npc, playerHeroId) &&
                !hasOtherRomancePartner(npc.heroId, playerHeroId, working, deceasedHeroIds, nativeRomancePartnersByHero)
        }
        return !nativeLoverUnsynced &&
            !isMarriedNativelyOrLocally(heroA, working, deceasedHeroIds) &&
            !isMarriedNativelyOrLocally(heroB, working, deceasedHeroIds) &&
            !isPlayerRomancePartner(heroA, playerHeroId) && !isPlayerRomancePartner(heroB, playerHeroId) &&
            !hasOtherRomancePartner(heroA.heroId, heroB.heroId, working, deceasedHeroIds, nativeRomancePartnersByHero) &&
            !hasOtherRomancePartner(heroB.heroId, heroA.heroId, working, deceasedHeroIds, nativeRomancePartnersByHero)
    }

    private fun isMarriedNativelyOrLocally(
        hero: HeroSnapshot,
        working: Map<HeroPair, Relationship>,
        deceasedHeroIds: Set<HeroId>,
    ): Boolean {
        if (hero.nativeSocial?.bonds?.spouse?.any { partnerId ->
                partnerId !in deceasedHeroIds
            } == true
        ) {
            return true
        }
        return working.values.any { rel ->
            if (rel.bond != BondType.SPOUSE) return@any false
            val otherId = when (hero.heroId) {
                rel.pair.heroA -> rel.pair.heroB
                rel.pair.heroB -> rel.pair.heroA
                else -> return@any false
            }
            otherId !in deceasedHeroIds
        }
    }

    private fun isPlayerSpouse(hero: HeroSnapshot, playerHeroId: HeroId): Boolean {
        if (hero.nativeSocial?.bonds?.spouse?.contains(playerHeroId) == true) return true
        val stage = hero.nativeSocial?.playerRelationship?.stage?.stage
        return stage == RelationStage.COUPLE || stage == RelationStage.SOULMATE || stage == RelationStage.LOVE_UNTIL_DEATH
    }

    private fun isPlayerRomancePartner(hero: HeroSnapshot, playerHeroId: HeroId?): Boolean {
        if (playerHeroId != null) {
            val bonds = hero.nativeSocial?.bonds
            if (bonds?.spouse?.contains(playerHeroId) == true || bonds.observeRomanceToward(playerHeroId).isPresent) {
                return true
            }
        }
        return hero.nativeSocial?.playerRelationship?.stage?.stage?.path == RelationPath.ROMANCE
    }

    private fun hasOtherRomancePartner(
        heroId: HeroId,
        excludePartnerId: HeroId,
        working: Map<HeroPair, Relationship>,
        deceasedHeroIds: Set<HeroId>,
        nativeRomancePartnersByHero: Map<HeroId, Set<HeroId>>,
    ): Boolean {
        if (nativeRomancePartnersByHero[heroId]?.any { it != excludePartnerId } == true) return true
        return working.values.any { rel ->
            if (rel.bond != BondType.BELOVED &&
                rel.bond != BondType.LOVER &&
                rel.bond != BondType.SPOUSE
            ) {
                return@any false
            }
            val otherId = when {
                rel.pair.heroA == heroId && rel.pair.heroB != excludePartnerId -> rel.pair.heroB
                rel.pair.heroB == heroId && rel.pair.heroA != excludePartnerId -> rel.pair.heroA
                else -> return@any false
            }
            otherId !in deceasedHeroIds
        }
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
        hero.nativeSocial?.bonds?.sworn?.forEach { otherId ->
            if (otherId != hero.heroId) swornPartnerIds += otherId
        }
        if (playerHeroId != null &&
            hero.heroId != playerHeroId &&
            hero.nativeSocial?.playerRelationship?.stage?.stage?.path == RelationPath.SWORN_BROTHERHOOD
        ) {
            swornPartnerIds += playerHeroId
        }
        for (rel in working.values) {
            if (rel.bond != BondType.SWORN_BOND) continue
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
    ): HeroSnapshot? = when {
        playerHeroId == null -> null
        heroA.heroId == playerHeroId -> heroB
        heroB.heroId == playerHeroId -> heroA
        else -> null
    }

    fun effectivePoints(
        relationship: Relationship,
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        playerHeroId: HeroId?,
    ): Int {
        val playerPartner = getPlayerNpcPartner(heroA, heroB, playerHeroId)
        val nativeTotal = playerPartner?.nativeSocial?.playerRelationship?.total
            ?: playerPartner?.nativePlayerMetrics?.total
        return if (nativeTotal != null) {
            maxOf(relationship.mutualPoints, nativeTotal)
        } else {
            relationship.mutualPoints
        }
    }
}
