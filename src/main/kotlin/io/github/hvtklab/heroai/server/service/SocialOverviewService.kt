package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.session.ServerStatusDto
import io.github.hvtklab.heroai.contract.social.crush.PlayerCrushStatusDto
import io.github.hvtklab.heroai.contract.social.crush.PlayerCrushesDto
import io.github.hvtklab.heroai.contract.social.journal.ReasonCode
import io.github.hvtklab.heroai.contract.social.journal.SocialEventDto
import io.github.hvtklab.heroai.contract.social.journal.SocialJournalDto
import io.github.hvtklab.heroai.contract.social.journal.SocialReasonDto
import io.github.hvtklab.heroai.contract.social.lookup.LookupFactDto
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
import io.github.hvtklab.heroai.contract.social.overview.SocialOverviewDto
import io.github.hvtklab.heroai.contract.social.overview.SocialRelationshipDto
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceType
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.HeroIdentityResolver
import io.github.hvtklab.heroai.server.infra.database.HeroAiDatabase
import io.github.hvtklab.heroai.server.infra.database.dao.BondEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.BridgeSessionDao
import io.github.hvtklab.heroai.server.infra.database.dao.FamilyEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.HeroDirectoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.HeroIdentityDao
import io.github.hvtklab.heroai.server.infra.database.dao.MemoryDao
import io.github.hvtklab.heroai.server.infra.database.dao.OrganizationEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.dao.PlayerCrushDao
import io.github.hvtklab.heroai.server.infra.database.dao.RelationshipDao
import io.github.hvtklab.heroai.server.infra.database.dao.SocialBondDao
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
    private val socialBondDao: SocialBondDao? = null,
    private val familyEvidenceDao: FamilyEvidenceDao? = null,
    private val scenarioProfileProvider: (String, Long?, Int) -> NativeScenarioProfileSnapshot? = { _, _, _ -> null },
    private val log: Logger = DiagLog.session,
    private val organizationEvidenceDao: OrganizationEvidenceDao? = null,
    private val heroDirectoryDao: HeroDirectoryDao? = null,
    private val bondEvidenceDao: BondEvidenceDao? = null,
    private val heroIdentityDao: HeroIdentityDao? = null,
) {
    private val worldContexts = WorldContextLoader(
        familyEvidenceDao, organizationEvidenceDao, heroDirectoryDao, relationshipDao,
        socialBondDao = socialBondDao, bondEvidenceDao = bondEvidenceDao, log = log,
        heroIdentityDao = heroIdentityDao,
    )

    suspend fun overview(): SocialOverviewDto = transactionRunner.inTransaction {
        val status = sessionService.getServerStatus()
        val key = status.activeCampaignKey?.value ?: return@inTransaction SocialOverviewDto(status)
        val session = bridgeSessionDao.active()?.takeIf { it.campaignKey == key }
        val names = session?.latestRosterJson
            ?.let { ContractJson.decodeFromString<Map<String, String>>(it) }.orEmpty()
        val cutoffDay = status.lastGameDate?.gameDay ?: Int.MAX_VALUE
        val activeBondsByPair = socialBondDao?.findActiveByCampaign(key)
            ?.associate { HeroPair.of(HeroId(it.heroAId), HeroId(it.heroBId)) to it.bondType }
            .orEmpty()
        val activeIds = worldContexts.activeHeroIds(key, cutoffDay, names)
        val evidence = worldContexts.evidence(
            key, cutoffDay, status.activeCampaign?.scenarioId?.value, scenarioProfileProvider(key, session?.epoch, cutoffDay),
            tolerateUnreadableFamily = true, sessionEpoch = session?.epoch,
            activeHeroIds = activeIds,
        )
        val preparedFamily = evidence.family

        SocialOverviewDto(
            status = status,
            relationships = relationshipDao.findActiveByCampaign(key, limit = 50).map { rel ->
                val pair = HeroPair.of(HeroId(rel.heroAId), HeroId(rel.heroBId))
                val bond = activeBondsByPair[pair]
                val familyFacts = SocialLookupProjector.projectFamilyFacts(
                    fromHeroId = rel.heroAId,
                    toHeroId = rel.heroBId,
                    preparedFamily = preparedFamily,
                    familyCoverage = evidence.familyCoverage,
                )
                val capAtBestFriend = preparedFamily != null &&
                    bond == null &&
                    preparedFamily.hasConfirmedKinship(rel.heroAId, rel.heroBId)
                rel.toDto(
                    names = names,
                    bond = bond,
                    familyFacts = familyFacts,
                    capAtBestFriend = capAtBestFriend,
                )
            },
            recentEvents = memoryDao.findRecentSocial(key, limit = 50).map { it.toDto() },
        )
    }

    companion object {
        const val DEFAULT_JOURNAL_LIMIT = 50
        const val MAX_JOURNAL_LIMIT = 500

        internal fun fromDatabase(
            database: HeroAiDatabase,
            sessionService: SessionService,
            transactions: TransactionRunner,
            proofs: ScenarioProofStore,
        ): SocialOverviewService = SocialOverviewService(
            sessionService, database.bridgeSessionDao(), database.relationshipDao(), database.memoryDao(), transactions,
            database.playerCrushDao(), database.socialBondDao(), database.familyEvidenceDao(),
            scenarioProfileProvider = proofs::profileFor,
            organizationEvidenceDao = database.organizationEvidenceDao(),
            heroDirectoryDao = database.heroDirectoryDao(),
            bondEvidenceDao = database.bondEvidenceDao(),
            heroIdentityDao = database.heroIdentityDao(),
        )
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
            val world = heroId?.let {
                worldContexts.lookup(
                    campaignKey, cutoffDay, it, rosterNames, status.activeCampaign?.scenarioId?.value,
                    scenarioProfileProvider(campaignKey, epoch, cutoffDay), sessionEpoch = epoch,
                )
            }
            val selectedVisible = world == null || world.directory.isEmpty() ||
                SocialLookupProjector.isLookupVisibleStatus(world.directory[world.identities.canonicalId(heroId.value)]?.status)
            val lookup = if (world != null) {
                if (selectedVisible) {
                    SocialLookupProjector.project(heroId.value, (playerId ?: heroId).value, world)
                } else {
                    io.github.hvtklab.heroai.contract.social.lookup.SocialLookupDto(
                        selectedHeroId = world.identities.canonicalId(heroId),
                        viewerHeroId = world.identities.canonicalId(playerId ?: heroId),
                        rows = emptyList(),
                        coverageNotices = emptyList(),
                    )
                }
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
            val identities = world?.identities ?: HeroIdentityResolver.EMPTY
            val canonicalHeroId = heroId?.let(identities::canonicalId)
            val canonicalPlayerId = playerId?.let(identities::canonicalId)
            val isCrush = heroId != null && (
                if (identities.isQuarantined(heroId.value)) heroId.value in crushHeroIds
                else identities.allKnownIds(heroId.value).any { it in crushHeroIds }
            )
            val canMarkCrush = if (world != null && selectedVisible && playerId != null && canonicalPlayerId != canonicalHeroId) {
                val targetCanonical = canonicalHeroId!!
                val playerCanonical = canonicalPlayerId!!
                val pair = world.relationship(targetCanonical, playerCanonical)
                val hasBlockingBond = !world.bondEvidenceAvailable ||
                    targetCanonical in SocialBondReconciler.blockingPlayerCrushPartners(playerCanonical, pair.episodes, pair.nativeBonds)
                evaluateCrushEligibility(
                    playerHeroId = playerId,
                    targetHeroId = heroId,
                    identities = identities,
                    hasBlockingBond = hasBlockingBond,
                    preparedFamily = world.evidence.family,
                    familyEvidenceAvailable = world.evidence.familyAvailable,
                ) == PlayerCrushEligibility.ALLOWED
            } else false

            val canonicalCrushIds = crushHeroIds.map { identities.canonicalId(it) }.distinct().map(::HeroId)

            if (world != null && log.isDebugEnabled) {
                log.debug(
                    DiagLog.line(
                        "lookup_world_context",
                        "campaignKey" to campaignKey,
                        "pairHits" to world.pairHits,
                        "pairMisses" to world.pairMisses,
                    ),
                )
            }

            SocialJournalDto(
                lookup = lookup,
                recentEvents = events.map { it.toDto() },
                isCrush = isCrush,
                canMarkCrush = canMarkCrush,
                crushHeroIds = canonicalCrushIds,
            )
        }

    suspend fun crushes(campaignKey: String, epoch: Long): PlayerCrushesDto = transactionRunner.inTransaction {
        val (session, status) = requireActiveSession(campaignKey, epoch)
        val cutoffDay = status.lastGameDate?.gameDay ?: Int.MAX_VALUE
        val rosterNames = session.latestRosterJson
            ?.let { ContractJson.decodeFromString<Map<String, String>>(it) }
            .orEmpty()
        val activeIds = worldContexts.activeHeroIds(campaignKey, cutoffDay, rosterNames)
        val identities = worldContexts.identities(campaignKey, cutoffDay, activeIds)
        val raw = playerCrushDao?.findHeroIdsByCampaign(campaignKey).orEmpty()
        PlayerCrushesDto(raw.map { identities.canonicalId(it) }.distinct().map(::HeroId))
    }

    suspend fun setCrush(campaignKey: String, epoch: Long, heroId: HeroId, isCrush: Boolean): PlayerCrushStatusDto? =
        transactionRunner.inTransaction {
            val (session, status) = requireActiveSession(campaignKey, epoch)
            val playerId = status.activeCampaign?.playerId ?: return@inTransaction null
            val cutoffDay = status.lastGameDate?.gameDay ?: Int.MAX_VALUE
            val rosterNames = session.latestRosterJson
                ?.let { ContractJson.decodeFromString<Map<String, String>>(it) }
                .orEmpty()
            val activeIds = worldContexts.activeHeroIds(campaignKey, cutoffDay, rosterNames)

            val identities: HeroIdentityResolver
            if (isCrush) {
                val evidence = worldContexts.evidence(
                    campaignKey, cutoffDay, status.activeCampaign?.scenarioId?.value, scenarioProfileProvider(campaignKey, epoch, cutoffDay),
                    tolerateUnreadableFamily = true, sessionEpoch = epoch,
                    activeHeroIds = activeIds,
                )
                identities = evidence.identities
                if (identities.canonicalId(playerId) == identities.canonicalId(heroId)) return@inTransaction null
                val hasBlockingBond = worldContexts.hasBlockingCrushBond(
                    campaignKey, cutoffDay, playerId, heroId, identities = identities,
                )
                val eligibility = evaluateCrushEligibility(
                    playerHeroId = playerId,
                    targetHeroId = heroId,
                    identities = identities,
                    hasBlockingBond = hasBlockingBond,
                    preparedFamily = evidence.family,
                    familyEvidenceAvailable = evidence.familyAvailable,
                )
                if (eligibility != PlayerCrushEligibility.ALLOWED) return@inTransaction null
                val canonicalTarget = identities.canonicalId(heroId)
                val existing = playerCrushDao?.findHeroIdsByCampaign(campaignKey).orEmpty()
                if (identities.allKnownIds(canonicalTarget.value).none { it in existing }) {
                    playerCrushDao?.upsert(PlayerCrushEntity(campaignKey, canonicalTarget.value, System.currentTimeMillis()))
                }
            } else {
                identities = worldContexts.identities(campaignKey, cutoffDay, activeIds)
                if (identities.canonicalId(playerId) == identities.canonicalId(heroId)) return@inTransaction null
                if (identities.isQuarantined(heroId.value)) {
                    // Uncertain/quarantined alias: remove ONLY the exact requested ID without touching others.
                    playerCrushDao?.delete(campaignKey, heroId.value)
                } else {
                    for (knownId in identities.allKnownIds(heroId.value)) {
                        playerCrushDao?.delete(campaignKey, knownId)
                    }
                }
            }
            val crushHeroIds = playerCrushDao?.findHeroIdsByCampaign(campaignKey).orEmpty()
            val quarantined = identities.isQuarantined(heroId.value)
            val representativeHeroId = if (quarantined) heroId else identities.canonicalId(heroId)
            val nowCrush = if (quarantined) {
                heroId.value in crushHeroIds
            } else {
                identities.allKnownIds(heroId.value).any { it in crushHeroIds }
            }
            PlayerCrushStatusDto(
                heroId = representativeHeroId,
                isCrush = nowCrush,
                crushHeroIds = crushHeroIds.map { identities.canonicalId(it) }.distinct().map(::HeroId),
            )
        }

    private fun evaluateCrushEligibility(
        playerHeroId: HeroId,
        targetHeroId: HeroId,
        identities: HeroIdentityResolver,
        hasBlockingBond: Boolean,
        preparedFamily: PreparedFamilyEvidence?,
        familyEvidenceAvailable: Boolean,
    ): PlayerCrushEligibility {
        if (identities.isQuarantined(playerHeroId.value) || identities.isQuarantined(targetHeroId.value)) {
            return PlayerCrushEligibility.DEFERRED
        }
        val canonicalPlayer = identities.canonicalId(playerHeroId)
        val canonicalTarget = identities.canonicalId(targetHeroId)
        return PlayerCrushPolicy.evaluate(
            playerHeroId = canonicalPlayer,
            targetHeroId = canonicalTarget,
            hasBlockingSpecialRole = hasBlockingBond,
            preparedFamily = preparedFamily,
            familyEvidenceAvailable = familyEvidenceAvailable,
        )
    }

    private suspend fun requireActiveSession(campaignKey: String, epoch: Long): Pair<BridgeSessionEntity, ServerStatusDto> {
        val session = bridgeSessionDao.requireSession(epoch, campaignKey, log)
        val status = sessionService.getServerStatus(session)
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

    private fun RelationshipEntity.toDto(
        names: Map<String, String>,
        bond: BondType?,
        familyFacts: List<LookupFactDto>,
        capAtBestFriend: Boolean,
    ): SocialRelationshipDto {
        val selectedMetrics = RelationMetrics(favor, respect, gratitude, approval)
        return SocialRelationshipDto(
            heroA = HeroRef(HeroId(heroAId), names[heroAId] ?: heroAId),
            heroB = HeroRef(HeroId(heroBId), names[heroBId] ?: heroBId),
            metrics = selectedMetrics,
            bond = bond,
            familyFacts = familyFacts,
            relationStage = stageAToB,
            relationLevel = FriendshipStages.levelForPoints(
                points = selectedMetrics.total,
                stage = stageAToB,
                bond = bond,
                capAtBestFriend = capAtBestFriend,
            ),
        )
    }
}
