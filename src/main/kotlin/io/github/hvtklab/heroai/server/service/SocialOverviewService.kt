package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.session.ServerStatusDto
import io.github.hvtklab.heroai.contract.social.crush.PlayerCrushStatusDto
import io.github.hvtklab.heroai.contract.social.crush.PlayerCrushesDto
import io.github.hvtklab.heroai.contract.social.journal.ReasonCode
import io.github.hvtklab.heroai.contract.social.journal.SocialEventDto
import io.github.hvtklab.heroai.contract.social.journal.SocialJournalDto
import io.github.hvtklab.heroai.contract.social.journal.SocialReasonDto
import io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.overview.SocialOverviewDto
import io.github.hvtklab.heroai.contract.social.overview.SocialRelationshipDto
import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.social.OrganizationAffiliationResolver
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationStatus
import io.github.hvtklab.heroai.server.infra.database.dao.BridgeSessionDao
import io.github.hvtklab.heroai.server.infra.database.dao.FamilyEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.HeroDirectoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.MemoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.OrganizationEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.PlayerCrushDao
import io.github.hvtklab.heroai.server.infra.database.dao.RelationshipDao
import io.github.hvtklab.heroai.server.infra.database.dao.SpecialRelationDao
import io.github.hvtklab.heroai.server.infra.database.entity.BridgeSessionEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PlayerCrushEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.logging.DiagLog
import org.slf4j.Logger

class SocialOverviewService(
    private val sessionService: SessionService,
    private val bridgeSessionDao: BridgeSessionDao,
    private val relationshipDao: RelationshipDao,
    private val memoryDao: MemoryDao,
    private val transactionRunner: TransactionRunner,
    private val playerCrushDao: PlayerCrushDao? = null,
    private val specialRelationDao: SpecialRelationDao? = null,
    private val familyEvidenceDao: FamilyEvidenceDao? = null,
    private val scenarioProfileProvider: (String) -> NativeScenarioProfileSnapshot? = { null },
    private val log: Logger = DiagLog.session,
    private val organizationEvidenceDao: OrganizationEvidenceDao? = null,
    private val heroDirectoryDao: HeroDirectoryDao? = null,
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

    companion object {
        const val DEFAULT_JOURNAL_LIMIT = 50
        const val MAX_JOURNAL_LIMIT = 500
    }

    suspend fun journal(
        campaignKey: String,
        epoch: Long,
        heroId: HeroId?,
        participantIds: List<String>? = null,
        limit: Int = DEFAULT_JOURNAL_LIMIT,
        category: MemoryCategory? = null,
    ): SocialJournalDto =
        transactionRunner.inTransaction {
            val (session, status) = requireActiveSession(campaignKey, epoch)
            val rosterNames = session.latestRosterJson
                ?.let { ContractJson.decodeFromString<Map<String, String>>(it) }
                .orEmpty()
            val cutoffDay = status.lastGameDate?.gameDay ?: Int.MAX_VALUE
            val playerId = status.activeCampaign?.playerId
            var preparedFamilyForJournal: PreparedFamilyEvidence? = null
            var familyAvailableForJournal = true
            val lookup = if (heroId != null) {
                val viewerHeroId = playerId?.value ?: heroId.value
                val directory = linkedMapOf<String, HeroDirectoryEntry>()
                // Seed from latestRosterJson as ACTIVE, then overlay persisted world-truth hero_directory.
                for ((id, name) in rosterNames) {
                    directory[id] = HeroDirectoryEntry(id, name, LookupPartnerStatus.ACTIVE)
                }
                for (entry in heroDirectoryDao?.findLatestAt(campaignKey, cutoffDay).orEmpty()) {
                    directory[entry.heroId] = HeroDirectoryEntry(entry.heroId, entry.name, entry.status)
                }

                // One atomic cutoff snapshot per evidence source inside this transaction.
                val familySnap = runCatching { familyEvidenceDao?.snapshotAt(campaignKey, cutoffDay) }
                    .onFailure { familyAvailableForJournal = false }
                    .getOrNull()
                val orgSnap = organizationEvidenceDao?.snapshotAt(campaignKey, cutoffDay)
                val preparedFamily = familySnap?.let { snap ->
                    PreparedFamilyEvidence.prepare(
                        campaignKey = campaignKey,
                        cutoffDay = cutoffDay,
                        edges = snap.edges,
                        coverage = snap.coverage,
                        scenarioId = status.activeCampaign?.scenarioId?.value,
                        organizationEdges = orgSnap?.edges.orEmpty(),
                        organizationCoverage = orgSnap?.coverage.orEmpty(),
                        scenarioProfile = scenarioProfileProvider(campaignKey),
                    )
                }
                preparedFamilyForJournal = preparedFamily
                val organizations = orgSnap?.let { snap ->
                    OrganizationAffiliationResolver.resolve(
                        campaignKey = campaignKey,
                        cutoffDay = cutoffDay,
                        edges = snap.edges,
                        coverage = snap.coverage,
                    )
                }
                val relationships = relationshipDao.findActiveByHero(campaignKey, heroId.value)
                val specialRelations = specialRelationDao?.findByOwner(campaignKey, heroId.value).orEmpty()

                SocialLookupProjector.project(
                    selectedHeroId = heroId.value,
                    viewerHeroId = viewerHeroId,
                    directory = directory,
                    relationships = relationships,
                    specialRelations = specialRelations,
                    preparedFamily = preparedFamily,
                    familyCoverage = familySnap?.coverage.orEmpty(),
                    organizations = organizations,
                )
            } else null
            val effectiveLimit = limit.coerceIn(1, MAX_JOURNAL_LIMIT)
            val events = when {
                participantIds != null -> if (participantIds.isEmpty()) emptyList()
                    else if (category != null) {
                        memoryDao.findRecentSocialByParticipantsAndCategory(
                            campaignKey,
                            participantIds.distinct(),
                            category,
                            effectiveLimit,
                        )
                    } else {
                        memoryDao.findRecentSocialByParticipants(campaignKey, participantIds.distinct(), effectiveLimit)
                    }
                heroId != null -> if (category != null) {
                    memoryDao.findRecentSocialByParticipantsAndCategory(campaignKey, listOf(heroId.value), category, effectiveLimit)
                } else {
                    memoryDao.findRecentSocialByParticipants(campaignKey, listOf(heroId.value), effectiveLimit)
                }
                else -> if (category != null) {
                    memoryDao.findRecentSocialByCategory(campaignKey, category, effectiveLimit)
                } else {
                    memoryDao.findRecentSocial(campaignKey, effectiveLimit)
                }
            }
            val crushHeroIds = playerCrushDao?.findHeroIdsByCampaign(campaignKey).orEmpty()
            val isCrush = heroId != null && heroId.value in crushHeroIds
            val canMarkCrush = if (heroId != null && playerId != null && playerId != heroId) {
                val pair = HeroPair.of(playerId, heroId)
                val hasBlockingSpecialRole = resolveDirectedRoles(campaignKey, playerId.value).containsKey(heroId.value) ||
                    relationshipDao.findActivePair(campaignKey, pair.heroA.value, pair.heroB.value)?.specialRole != null
                PlayerCrushPolicy.evaluate(
                    playerHeroId = playerId,
                    targetHeroId = heroId,
                    hasBlockingSpecialRole = hasBlockingSpecialRole,
                    preparedFamily = preparedFamilyForJournal,
                    familyEvidenceAvailable = familyAvailableForJournal,
                ) == PlayerCrushEligibility.ALLOWED
            } else {
                false
            }

            SocialJournalDto(
                lookup = lookup,
                recentEvents = events.map { it.toDto() },
                isCrush = isCrush,
                canMarkCrush = canMarkCrush,
                crushHeroIds = crushHeroIds.map(::HeroId),
            )
        }

    suspend fun crushes(campaignKey: String, epoch: Long): PlayerCrushesDto = transactionRunner.inTransaction {
        requireActiveSession(campaignKey, epoch)
        PlayerCrushesDto(playerCrushDao?.findHeroIdsByCampaign(campaignKey).orEmpty().map(::HeroId))
    }

    suspend fun setCrush(campaignKey: String, epoch: Long, heroId: HeroId, isCrush: Boolean): PlayerCrushStatusDto? =
        transactionRunner.inTransaction {
            val (_, status) = requireActiveSession(campaignKey, epoch)
            if (status.activeCampaign?.playerId == heroId) return@inTransaction null

            if (isCrush) {
                val playerId = status.activeCampaign?.playerId ?: return@inTransaction null
                val cutoffDay = status.lastGameDate?.gameDay ?: Int.MAX_VALUE
                val pair = HeroPair.of(playerId, heroId)
                val hasBlockingSpecialRole = resolveDirectedRoles(campaignKey, playerId.value).containsKey(heroId.value) ||
                    relationshipDao.findActivePair(campaignKey, pair.heroA.value, pair.heroB.value)?.specialRole != null
                var familyAvailable = true
                val familySnap = runCatching { familyEvidenceDao?.snapshotAt(campaignKey, cutoffDay) }
                    .onFailure { familyAvailable = false }
                    .getOrNull()
                val orgSnap = organizationEvidenceDao?.snapshotAt(campaignKey, cutoffDay)
                val preparedFamily = familySnap?.let { snap ->
                    PreparedFamilyEvidence.prepare(
                        campaignKey = campaignKey,
                        cutoffDay = cutoffDay,
                        edges = snap.edges,
                        coverage = snap.coverage,
                        scenarioId = status.activeCampaign?.scenarioId?.value,
                        organizationEdges = orgSnap?.edges.orEmpty(),
                        organizationCoverage = orgSnap?.coverage.orEmpty(),
                        scenarioProfile = scenarioProfileProvider(campaignKey),
                    )
                }
                val eligibility = PlayerCrushPolicy.evaluate(
                    playerHeroId = playerId,
                    targetHeroId = heroId,
                    hasBlockingSpecialRole = hasBlockingSpecialRole,
                    preparedFamily = preparedFamily,
                    familyEvidenceAvailable = familyAvailable,
                )
                if (eligibility != PlayerCrushEligibility.ALLOWED) return@inTransaction null
                playerCrushDao?.upsert(PlayerCrushEntity(campaignKey, heroId.value, System.currentTimeMillis()))
            } else {
                playerCrushDao?.delete(campaignKey, heroId.value)
            }
            val crushHeroIds = playerCrushDao?.findHeroIdsByCampaign(campaignKey).orEmpty()
            PlayerCrushStatusDto(
                heroId = heroId,
                isCrush = heroId.value in crushHeroIds,
                crushHeroIds = crushHeroIds.map(::HeroId),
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

    private fun lookupOrder(selectedHeroId: HeroId): Comparator<RelationshipEntity> =
        compareBy<RelationshipEntity> { entity ->
            val viewerPoints = if (entity.heroBId == selectedHeroId.value) entity.totalRelationPointsBToA else entity.totalRelationPoints
            val isSevereHostile = viewerPoints <= FriendshipStages.GRUDGE_THRESHOLD
            if (entity.specialRole != null || isSevereHostile) 0 else 1
        }
            .thenByDescending { entity ->
                kotlin.math.abs(
                    if (entity.heroBId == selectedHeroId.value) entity.totalRelationPointsBToA else entity.totalRelationPoints,
                )
            }
            .thenBy { it.heroAId }
            .thenBy { it.heroBId }
    private fun MemoryEntity.toDto(): SocialEventDto {
        val day = gameDay - 1
        val primary = primaryReasonCode?.trim()?.takeIf { it.isNotEmpty() }?.let { SocialReasonDto(ReasonCode(it)) }
        val details = decodeReasonDetails(reasonDetailsJson, primary?.code)
        return SocialEventDto(
            id = id,
            date = GameDate(day / 372, (day % 372) / 31 + 1, day % 31 + 1),
            category = category.name,
            description = content,
            localizedDescription = localizedDescriptionJson?.let { ContractJson.decodeFromString<LocalizedText>(it) },
            primaryReason = primary,
            reasonDetails = details,
        )
    }

    private fun decodeReasonDetails(rawJson: String?, primaryCode: ReasonCode?): List<SocialReasonDto> {
        if (rawJson.isNullOrBlank()) return emptyList()
        val parsed = runCatching { ContractJson.decodeFromString<List<SocialReasonDto>>(rawJson) }
            .getOrElse {
                runCatching { ContractJson.decodeFromString<List<String>>(rawJson) }.getOrDefault(emptyList()).mapNotNull { entry ->
                    val trimmed = entry.trim()
                    if (trimmed.isEmpty()) return@mapNotNull null
                    val eq = trimmed.indexOf('=')
                    if (eq > 0) {
                        val key = trimmed.substring(0, eq).trim().uppercase()
                        val value = trimmed.substring(eq + 1).trim()
                        SocialReasonDto(ReasonCode(key), mapOf("value" to value))
                    } else {
                        SocialReasonDto(ReasonCode(trimmed.uppercase()))
                    }
                }
            }
        return if (primaryCode == null) parsed else parsed.filter { it.code != primaryCode }
    }

    private suspend fun resolveDirectedRoles(campaignKey: String, viewerHeroId: String): Map<String, SpecialRelationType> {
        val dao = specialRelationDao ?: return emptyMap()
        val rows = dao.findByOwner(campaignKey, viewerHeroId)
        if (rows.isEmpty()) return emptyMap()
        val result = HashMap<String, SpecialRelationType>(rows.size)
        // Blood kinship remains true even if a parent/sibling is deceased (ENDED), while active bonds take precedence.
        for (row in rows) {
            if (row.role.isBloodRelative) {
                result[row.partnerId] = row.role
            }
        }
        for (row in rows) {
            if (row.status == SpecialRelationStatus.ACTIVE) {
                result[row.partnerId] = row.role
            }
        }
        return result
    }

    private fun RelationshipEntity.toDto(
        names: Map<String, String>,
        viewerHeroId: String? = null,
        directedRoles: Map<String, SpecialRelationType> = emptyMap(),
        capAtBestFriend: Boolean = false,
    ): SocialRelationshipDto {
        val useBToA = viewerHeroId != null && viewerHeroId == heroBId
        val partnerId = if (useBToA) heroAId else heroBId
        val resolvedRole = if (viewerHeroId != null) {
            // A canonical blood label describes B from A. Never mirror it onto A.
            directedRoles[partnerId] ?: specialRole?.takeUnless { useBToA && it.isBloodRelative }
        } else specialRole
        val selectedMetrics = if (useBToA) {
            RelationMetrics(favorBToA, respectBToA, gratitudeBToA, approvalBToA)
        } else {
            RelationMetrics(favor, respect, gratitude, approval)
        }
        val selectedStage = if (useBToA) stageBToA else stageAToB
        return SocialRelationshipDto(
            heroA = HeroRef(HeroId(heroAId), names[heroAId] ?: heroAId),
            heroB = HeroRef(HeroId(heroBId), names[heroBId] ?: heroBId),
            metrics = selectedMetrics,
            specialRole = resolvedRole,
            relationStage = selectedStage,
            relationLevel = FriendshipStages.levelForPoints(
                points = selectedMetrics.total,
                stage = selectedStage,
                specialRole = resolvedRole,
                capAtBestFriend = capAtBestFriend,
            ),
        )
    }
}
