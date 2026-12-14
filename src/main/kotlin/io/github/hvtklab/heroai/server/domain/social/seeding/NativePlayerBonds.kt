package io.github.hvtklab.heroai.server.domain.social.seeding

import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.feature.friendship.FriendshipStageUpdater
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
            npc.playerRelation == HeroRelationType.SPOUSE -> {
                native.copy(type = HeroRelationType.SPOUSE)
            }

            npc.playerRelation == HeroRelationType.SWORN_SIBLING && native.type != HeroRelationType.SPOUSE -> {
                native.copy(type = HeroRelationType.SWORN_SIBLING)
            }

            npc.playerRelation == HeroRelationType.LOVER &&
                FriendshipStageUpdater.isMutableFriendshipStage(native.type) -> {
                native.copy(type = HeroRelationType.LOVER)
            }

            else -> FriendshipStageUpdater.updateStage(native)
        }

        if (updated != existing) add(updated)
    }
}
