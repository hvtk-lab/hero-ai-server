package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.dao.SocialBondDao
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity

/** Working lifecycle state for sequential simulation commands in one write transaction. */
internal class SimulationBondIndex(episodes: List<SocialBondEntity>) {
    private val byPair = episodes.asSequence()
        .filter { !it.isReverted && it.status != SocialBondStatus.ENDED }
        .groupBy { HeroPair(HeroId(it.heroAId), HeroId(it.heroBId)) }
        .toMutableMap()

    suspend fun record(dao: SocialBondDao, key: String, day: Int, command: SetRelationCommand): Boolean {
        val current = byPair[command.pair].orEmpty()
        val diff = SocialBondReconciler.planSimulationBond(key, command.pair, command.relation, day, current)
        if (diff.blocked) return false
        if (diff.isEmpty) return true
        val inserted = dao.applyReconciliation(diff)
        val ended = diff.endings.mapTo(hashSetOf()) { it.id }
        byPair[command.pair] = current.filterNot { it.id in ended } + inserted
        return true
    }
}
