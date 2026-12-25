package io.github.hvtklab.heroai.server.domain.social.seeding

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.RelationType
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.deriveServerRelationType
import io.github.hvtklab.heroai.server.domain.social.model.toServerRelationType

internal fun nativePlayerBonds(
    heroes: List<HeroSnapshot>,
    playerHeroId: HeroId,
    working: Map<HeroPair, Relationship>,
): List<Relationship> = buildList {
    for (npc in heroes) {
        if (npc.heroId == playerHeroId) continue
        val pair = HeroPair.of(playerHeroId, npc.heroId)
        val existing = working[pair] ?: Relationship(pair = pair)
        val observedPlayer = npc.nativeSocial?.playerRelationship
        val observedMetrics = observedPlayer?.metrics?.let {
            RelationMetrics(it.favor, it.respect, it.gratitude, it.approval)
        } ?: npc.nativePlayerMetrics
        val specialWithPlayer = npc.nativeSocial?.specialRelations?.get(playerHeroId)
        val playerRelation = observedPlayer?.deriveServerRelationType(specialWithPlayer)
            ?: specialWithPlayer?.toServerRelationType()
            ?: RelationType.STRANGER
        val native = existing.copy(metrics = observedMetrics)
        val updated = when {
            playerRelation == RelationType.SPOUSE -> {
                native.copy(type = RelationType.SPOUSE)
            }

            playerRelation == RelationType.SWORN_BOND &&
                native.type != RelationType.SPOUSE &&
                native.type != RelationType.BELOVED &&
                native.type != RelationType.LOVER -> {
                native.copy(type = RelationType.SWORN_BOND)
            }

            (playerRelation == RelationType.BELOVED || playerRelation == RelationType.LOVER) &&
                FriendshipStages.isMutableFriendshipStage(native.type) -> {
                native.copy(type = playerRelation)
            }

            playerRelation == RelationType.HOSTILE &&
                FriendshipStages.isMutableFriendshipStage(native.type) -> {
                native.copy(type = RelationType.HOSTILE)
            }

            else -> FriendshipStages.updateStage(native)
        }

        if (updated != existing) add(updated)
    }
}
