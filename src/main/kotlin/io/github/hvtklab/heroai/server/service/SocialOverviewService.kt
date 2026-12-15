package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.HeroRef
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.dashboard.SocialEventDto
import io.github.hvtklab.heroai.contract.dashboard.SocialOverviewDto
import io.github.hvtklab.heroai.contract.dashboard.SocialRelationshipDto
import io.github.hvtklab.heroai.server.infra.database.dao.BridgeSessionDao
import io.github.hvtklab.heroai.server.infra.database.dao.MemoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.RelationshipDao
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.logging.DiagLog
import org.slf4j.Logger

class SocialOverviewService(
    private val sessionService: SessionService,
    private val bridgeSessionDao: BridgeSessionDao,
    private val relationshipDao: RelationshipDao,
    private val memoryDao: MemoryDao,
    private val transactionRunner: TransactionRunner,
    private val log: Logger = DiagLog.session,
) {
    suspend fun overview(): SocialOverviewDto = transactionRunner.inTransaction {
        val status = sessionService.getServerStatus()
        val key = status.activeCampaignKey?.value ?: return@inTransaction SocialOverviewDto(status)
        val names = bridgeSessionDao.active()?.takeIf { it.campaignKey == key }?.latestRosterJson
            ?.let { ContractJson.decodeFromString<Map<String, String>>(it) }.orEmpty()

        SocialOverviewDto(
            status = status,
            relationships = relationshipDao.findActiveByCampaign(key, limit = 50).map { it.toDto(names) },
            recentEvents = memoryDao.findRecentSocial(key, limit = 50).map { it.toDto() },
        )
    }

    suspend fun journal(campaignKey: String, epoch: Long, heroId: HeroId?, participantIds: List<String>? = null): SocialOverviewDto =
        transactionRunner.inTransaction {
            val session = bridgeSessionDao.requireSession(epoch, campaignKey, log)
            val status = sessionService.getServerStatus()
            if (status.activeCampaignKey?.value != campaignKey) {
                log.warn(
                    DiagLog.line(
                        "session_conflict",
                        "reason" to "stale_session",
                        "campaignKey" to campaignKey,
                        "requestedEpoch" to epoch,
                        "activeCampaignKey" to status.activeCampaignKey?.value,
                        "activeEpoch" to session.epoch,
                    ),
                )
                throw BridgeSessionConflict("stale_session", session.epoch)
            }
            val playerId = status.activeCampaign?.playerId
            val relationship = if (heroId != null && playerId != null && heroId != playerId) {
                val pair = HeroPair.of(playerId, heroId)
                relationshipDao.findActivePair(campaignKey, pair.heroA.value, pair.heroB.value)
            } else null
            val names = session.latestRosterJson?.let { ContractJson.decodeFromString<Map<String, String>>(it) }.orEmpty()
            val events = when {
                participantIds != null -> if (participantIds.isEmpty()) emptyList()
                    else memoryDao.findRecentSocialByParticipants(campaignKey, participantIds.distinct(), limit = 50)
                heroId != null -> memoryDao.findRecentSocialByParticipants(campaignKey, listOf(heroId.value), limit = 50)
                else -> memoryDao.findRecentSocial(campaignKey, limit = 50)
            }

            SocialOverviewDto(status, listOfNotNull(relationship?.toDto(names)), events.map { it.toDto() })
        }

    private fun RelationshipEntity.toDto(names: Map<String, String>) = SocialRelationshipDto(
        HeroRef(HeroId(heroAId), names[heroAId] ?: heroAId),
        HeroRef(HeroId(heroBId), names[heroBId] ?: heroBId),
        relationType,
        RelationMetrics(favor, respect, gratitude, approval),
    )

    private fun MemoryEntity.toDto(): SocialEventDto {
        val day = gameDay - 1
        return SocialEventDto(
            id = id,
            date = GameDate(day / 372, (day % 372) / 31 + 1, day % 31 + 1),
            category = category.name,
            description = content,
            localizedDescription = localizedDescriptionJson?.let { ContractJson.decodeFromString<LocalizedText>(it) },
        )
    }
}
