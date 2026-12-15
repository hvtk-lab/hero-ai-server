package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.HeroRef
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.dashboard.ServerStatusDto
import io.github.hvtklab.heroai.contract.dashboard.SocialEventDto
import io.github.hvtklab.heroai.contract.dashboard.SocialOverviewDto
import io.github.hvtklab.heroai.contract.dashboard.SocialRelationshipDto
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.infra.database.dao.BridgeSessionDao
import io.github.hvtklab.heroai.server.infra.database.dao.MemoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.PlayerCrushDao
import io.github.hvtklab.heroai.server.infra.database.dao.RelationshipDao
import io.github.hvtklab.heroai.server.infra.database.entity.BridgeSessionEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PlayerCrushEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.logging.DiagLog
import kotlinx.serialization.Serializable
import org.slf4j.Logger

@Serializable
data class SocialJournalDto(
    val status: ServerStatusDto,
    val relationships: List<SocialRelationshipDto> = emptyList(),
    val recentEvents: List<SocialEventDto> = emptyList(),
    val isCrush: Boolean = false,
    val crushHeroIds: List<String> = emptyList(),
)

@Serializable
data class SetPlayerCrushRequest(
    val heroId: String,
    val isCrush: Boolean,
)

@Serializable
data class PlayerCrushStatusDto(
    val heroId: String,
    val isCrush: Boolean,
    val crushHeroIds: List<String> = emptyList(),
)

@Serializable
data class PlayerCrushesDto(
    val crushHeroIds: List<String> = emptyList(),
)

class SocialOverviewService(
    private val sessionService: SessionService,
    private val bridgeSessionDao: BridgeSessionDao,
    private val relationshipDao: RelationshipDao,
    private val memoryDao: MemoryDao,
    private val transactionRunner: TransactionRunner,
    private val playerCrushDao: PlayerCrushDao? = null,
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

    suspend fun journal(campaignKey: String, epoch: Long, heroId: HeroId?, participantIds: List<String>? = null): SocialJournalDto =
        transactionRunner.inTransaction {
            val (session, status) = requireActiveSession(campaignKey, epoch)
            val playerId = status.activeCampaign?.playerId
            val names = session.latestRosterJson?.let { ContractJson.decodeFromString<Map<String, String>>(it) }.orEmpty()
            val relationships = if (heroId != null) {
                relationshipDao.findActiveByHero(campaignKey, heroId.value)
                    .sortedWith(lookupOrder(heroId, playerId))
                    .map { it.toDto(names) }
            } else emptyList()
            val events = when {
                participantIds != null -> if (participantIds.isEmpty()) emptyList()
                    else memoryDao.findRecentSocialByParticipants(campaignKey, participantIds.distinct(), limit = 50)
                heroId != null -> memoryDao.findRecentSocialByParticipants(campaignKey, listOf(heroId.value), limit = 50)
                else -> memoryDao.findRecentSocial(campaignKey, limit = 50)
            }
            val crushHeroIds = playerCrushDao?.findHeroIdsByCampaign(campaignKey).orEmpty()
            val isCrush = heroId != null && heroId.value in crushHeroIds

            SocialJournalDto(
                status = status,
                relationships = relationships,
                recentEvents = events.map { it.toDto() },
                isCrush = isCrush,
                crushHeroIds = crushHeroIds,
            )
        }

    suspend fun crushes(campaignKey: String, epoch: Long): PlayerCrushesDto = transactionRunner.inTransaction {
        requireActiveSession(campaignKey, epoch)
        PlayerCrushesDto(playerCrushDao?.findHeroIdsByCampaign(campaignKey).orEmpty())
    }

    suspend fun setCrush(campaignKey: String, epoch: Long, heroId: HeroId, isCrush: Boolean): PlayerCrushStatusDto? =
        transactionRunner.inTransaction {
            val (_, status) = requireActiveSession(campaignKey, epoch)
            if (status.activeCampaign?.playerId == heroId) return@inTransaction null

            if (isCrush) {
                playerCrushDao?.upsert(PlayerCrushEntity(campaignKey, heroId.value, System.currentTimeMillis()))
            } else {
                playerCrushDao?.delete(campaignKey, heroId.value)
            }
            val crushHeroIds = playerCrushDao?.findHeroIdsByCampaign(campaignKey).orEmpty()
            PlayerCrushStatusDto(
                heroId = heroId.value,
                isCrush = heroId.value in crushHeroIds,
                crushHeroIds = crushHeroIds,
            )
        }

    private suspend fun requireActiveSession(campaignKey: String, epoch: Long): Pair<BridgeSessionEntity, ServerStatusDto> {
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
        return session to status
    }

    private fun lookupOrder(selectedHeroId: HeroId, playerId: HeroId?): Comparator<RelationshipEntity> =
        compareBy<RelationshipEntity> { entity ->
            when {
                playerId != null &&
                    selectedHeroId != playerId &&
                    (entity.heroAId == playerId.value || entity.heroBId == playerId.value) -> 0
                entity.relationType in MAJOR_BOND_TYPES -> 1
                else -> 2
            }
        }
            .thenByDescending { it.totalRelationPoints }
            .thenBy { it.heroAId }
            .thenBy { it.heroBId }

    private fun RelationshipEntity.toDto(names: Map<String, String>) = SocialRelationshipDto(
        HeroRef(HeroId(heroAId), names[heroAId] ?: heroAId),
        HeroRef(HeroId(heroBId), names[heroBId] ?: heroBId),
        relationType,
        RelationMetrics(favor, respect, gratitude, approval),
        relationLevel = FriendshipStages.pointsToLevel(totalRelationPoints),
    )

    private fun MemoryEntity.toDto(): SocialEventDto {
        val day = gameDay - 1
        return SocialEventDto(
            id = id,
            date = GameDate(day / 372, (day % 372) / 31 + 1, day % 31 + 1),
            category = category.name,
            description = content,
            localizedDescription = localizedDescriptionJson?.let { ContractJson.decodeFromString<LocalizedText>(it) },
            primaryReasonCode = primaryReasonCode,
            reasonDetails = reasonDetailsJson?.let { ContractJson.decodeFromString<List<String>>(it) }.orEmpty(),
        )
    }

    private companion object {
        val MAJOR_BOND_TYPES = setOf(
            HeroRelationType.SPOUSE,
            HeroRelationType.SWORN_SIBLING,
            HeroRelationType.LOVER,
            HeroRelationType.PARENT,
            HeroRelationType.CHILD,
            HeroRelationType.SIBLING,
            HeroRelationType.RIVAL,
            HeroRelationType.HOSTILE,
        )
    }
}
