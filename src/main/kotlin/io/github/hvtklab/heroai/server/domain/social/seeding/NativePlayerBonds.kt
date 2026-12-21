package io.github.hvtklab.heroai.server.domain.social.seeding

import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationType
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.Relationship

internal fun nativePlayerBonds(
    heroes: List<HeroSnapshot>,
    playerHeroId: HeroId,
    working: Map<HeroPair, Relationship>,
): List<Relationship> = buildList {
    for (npc in heroes) {
        if (npc.heroId == playerHeroId) continue
        val pair = HeroPair.of(playerHeroId, npc.heroId)
        val existing = working[pair] ?: Relationship(pair = pair)
        val native = existing.copy(metrics = npc.nativePlayerMetrics)
        val updated = when {
            npc.playerRelation == RelationType.SPOUSE -> {
                native.copy(type = RelationType.SPOUSE)
            }

            npc.playerRelation == RelationType.SWORN_BOND &&
                native.type != RelationType.SPOUSE &&
                native.type != RelationType.LOVER -> {
                native.copy(type = RelationType.SWORN_BOND)
            }

            npc.playerRelation == RelationType.LOVER &&
                FriendshipStages.isMutableFriendshipStage(native.type) -> {
                native.copy(type = RelationType.LOVER)
            }

            npc.playerRelation == RelationType.HOSTILE &&
                FriendshipStages.isMutableFriendshipStage(native.type) -> {
                native.copy(type = RelationType.HOSTILE)
            }

            else -> FriendshipStages.updateStage(native)
        }

        if (updated != existing) add(updated)
    }
}
