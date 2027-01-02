package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.social.lookup.LookupFactCode
import io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemorySource
import io.github.hvtklab.heroai.server.domain.memory.ParticipantRole
import io.github.hvtklab.heroai.server.domain.social.model.EvidenceCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import kotlin.random.Random
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.HeroDirectoryEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryParticipantEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PlayerCrushEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationScope
import io.github.hvtklab.heroai.server.infra.database.entity.OrganizationEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class SocialOverviewServiceTest {
    private val playerId = HeroId("hero_player")
    private val targetId = HeroId("hero_diaochan")

    @Test
    fun journalReturnsNpcRelationshipsEvenWhenPlayerHasNoBondOrStrangerOnly() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-social-overview-npc-test").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)

        try {
            val tx = RoomTransactionRunner(db)
            val sessionService = SessionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
                bridgeSessionDao = db.bridgeSessionDao(),
            )
            val overviewService = SocialOverviewService(
                sessionService = sessionService,
                bridgeSessionDao = db.bridgeSessionDao(),
                relationshipDao = db.relationshipDao(),
                memoryDao = db.memoryDao(),
                transactionRunner = tx,
                playerCrushDao = db.playerCrushDao(),
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )

            val sync = sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(playerId, ScenarioId("s190"), "Player", 160),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(playerId, "Player"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey.value
            db.bridgeSessionDao().upsert(
                db.bridgeSessionDao().requireSession(1L, key).copy(
                    latestRosterJson = ContractJson.encodeToString(
                        mapOf(
                            playerId.value to "Player",
                            targetId.value to "Diao Chan",
                            "hero_lubu" to "Lu Bu",
                            "hero_wangyun" to "Wang Yun",
                            "hero_sibling_zero" to "Zero Sibling",
                            "hero_blood_feud" to "Blood Feud",
                        ),
                    ),
                ),
            )

            db.relationshipDao().upsertAll(
                listOf(
                    // Player <-> Target is stranger -> must be excluded
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = targetId.value,
                        heroBId = playerId.value,
                        gameDay = 10,
                        favor = 20,
                        favorBToA = 20,
                    ),
                    // NPC <-> NPC bonds
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = targetId.value,
                        heroBId = "hero_lubu",
                        gameDay = 10,
                        favor = 400,
                        respect = 200,
                        favorBToA = 400,
                        respectBToA = 200,
                        stageAToB = RelationStage.LOVER,
                        stageBToA = RelationStage.LOVER,
                    ),
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = targetId.value,
                        heroBId = "hero_wangyun",
                        gameDay = 10,
                        favor = 250,
                        respect = 250,
                        favorBToA = 250,
                        respectBToA = 250,
                        stageAToB = RelationStage.SAME_BLOOD,
                        stageBToA = RelationStage.SAME_BLOOD,
                    ),
                ),
            )
            db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = key,
                    heroAId = minOf(targetId.value, "hero_lubu"),
                    heroBId = maxOf(targetId.value, "hero_lubu"),
                    bondType = BondType.LOVER,
                    status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.NATIVE,
                    startedDay = 10,
                ),
            )
            db.familyEvidenceDao().insertEdges(
                listOf(
                    FamilyEvidenceEdgeEntity(
                        campaignKey = key,
                        ownerId = targetId.value,
                        targetId = "hero_wangyun",
                        source = FamilyEvidenceSource.LIVE,
                        slot = FamilyEvidenceSlot.FATHERS,
                        role = FamilyEdgeRole.FATHER,
                        observedDay = 10,
                    ),
                ),
            )
            db.playerCrushDao().upsert(PlayerCrushEntity(key, targetId.value, 1_000L))

            val journal = overviewService.journal(key, 1L, targetId)
            assertTrue(journal.isCrush)
            assertEquals(listOf(targetId), journal.crushHeroIds)
            assertEquals(listOf("hero_lubu", "hero_wangyun"), journal.lookup!!.rows.map { it.partner.heroId.value })
            assertEquals(listOf("Lu Bu", "Wang Yun"), journal.lookup!!.rows.map { it.partner.name })

            // Deep negative feud (-950) must rank ahead of 0-point blood relatives in Lookup ordering.
            db.relationshipDao().upsertAll(
                listOf(
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = targetId.value,
                        heroBId = "hero_sibling_zero",
                        gameDay = 10,
                        favor = 0,
                        favorBToA = 0,
                        stageAToB = RelationStage.SAME_BLOOD,
                        stageBToA = RelationStage.SAME_BLOOD,
                    ),
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = targetId.value,
                        heroBId = "hero_blood_feud",
                        gameDay = 10,
                        favor = -950,
                        favorBToA = 0,
                    ),
                ),
            )
            db.familyEvidenceDao().insertEdges(
                listOf(
                    FamilyEvidenceEdgeEntity(
                        campaignKey = key,
                        ownerId = targetId.value,
                        targetId = "hero_sibling_zero",
                        source = FamilyEvidenceSource.LIVE,
                        slot = FamilyEvidenceSlot.SIBLINGS,
                        role = FamilyEdgeRole.BROTHER,
                        observedDay = 10,
                    ),
                ),
            )
            val orderedIds = overviewService.journal(key, 1L, targetId).lookup!!.rows.map { it.partner.heroId.value }
            assertEquals(
                listOf("hero_blood_feud", "hero_lubu", "hero_wangyun", "hero_sibling_zero"),
                orderedIds,
            )
            assertEquals(null, overviewService.journal(key, 1L, null).lookup)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun journalOrdersMajorBondsAndGrudgesFirstThenRemainingTiesIncludingPlayerAndAtOddsByScoreDescending() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-social-overview-order-test").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)

        try {
            val tx = RoomTransactionRunner(db)
            val sessionService = SessionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
                bridgeSessionDao = db.bridgeSessionDao(),
            )
            val overviewService = SocialOverviewService(
                sessionService = sessionService,
                bridgeSessionDao = db.bridgeSessionDao(),
                relationshipDao = db.relationshipDao(),
                memoryDao = db.memoryDao(),
                transactionRunner = tx,
                playerCrushDao = db.playerCrushDao(),
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )

            val sync = sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(playerId, ScenarioId("s190"), "Player", 160),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(playerId, "Player"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey.value
            db.bridgeSessionDao().upsert(
                db.bridgeSessionDao().requireSession(1L, key).copy(
                    latestRosterJson = ContractJson.encodeToString(
                        mapOf(
                            playerId.value to "Player",
                            targetId.value to "Diao Chan",
                            "npc_spouse" to "Spouse",
                            "npc_rival_b" to "Rival B",
                            "npc_rival_a" to "Rival A",
                            "npc_hostile" to "Hostile",
                            "npc_sibling" to "Sibling",
                            "npc_close" to "Close",
                            "npc_friend" to "Friend",
                        ),
                    ),
                ),
            )

            db.relationshipDao().upsertAll(
                listOf(
                    // Tier 1 (regular): Player <-> Target with low ACQUAINTANCE score is no longer pinned above bonds/friends
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = targetId.value,
                        heroBId = playerId.value,
                        gameDay = 10,
                        favor = 110,
                        favorBToA = 110,
                    ),
                    // Tier 0: Major bonds & Grudge+ hostile ties (sorted by |score| descending, then heroAId/heroBId ascending)
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = targetId.value,
                        heroBId = "npc_spouse",
                        gameDay = 10,
                        favor = 900,
                        favorBToA = 900,
                        stageAToB = RelationStage.COUPLE,
                        stageBToA = RelationStage.COUPLE,
                    ),
                    // Tier 1 (regular): AT_ODDS (-100 > GRUDGE -150) stays in regular tier rather than jumping above friends
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = targetId.value,
                        heroBId = "npc_rival_b",
                        gameDay = 10,
                        favor = -100,
                        favorBToA = -100,
                    ),
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = targetId.value,
                        heroBId = "npc_rival_a",
                        gameDay = 10,
                        favor = -100,
                        favorBToA = -100,
                    ),
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = targetId.value,
                        heroBId = "npc_hostile",
                        gameDay = 10,
                        favor = -193,
                        favorBToA = -193,
                    ),
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = targetId.value,
                        heroBId = "npc_sibling",
                        gameDay = 10,
                        favor = 300,
                        favorBToA = 300,
                        stageAToB = RelationStage.SAME_BLOOD,
                        stageBToA = RelationStage.SAME_BLOOD,
                    ),
                    // Tier 2: Remaining non-stranger ties (even if higher score than a major bond)
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = targetId.value,
                        heroBId = "npc_close",
                        gameDay = 10,
                        favor = 700,
                        favorBToA = 700,
                        stageAToB = RelationStage.GOOD_FRIEND,
                        stageBToA = RelationStage.GOOD_FRIEND,
                    ),
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = targetId.value,
                        heroBId = "npc_friend",
                        gameDay = 10,
                        favor = 350,
                        favorBToA = 350,
                        stageAToB = RelationStage.FRIEND,
                        stageBToA = RelationStage.FRIEND,
                    ),
                    // Excluded stranger
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = targetId.value,
                        heroBId = "npc_stranger",
                        gameDay = 10,
                        favor = 50,
                        favorBToA = 50,
                    ),
                ),
            )
            db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = key,
                    heroAId = minOf(targetId.value, "npc_spouse"),
                    heroBId = maxOf(targetId.value, "npc_spouse"),
                    bondType = BondType.SPOUSE,
                    status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.NATIVE,
                    startedDay = 10,
                ),
            )
            db.familyEvidenceDao().insertEdges(
                listOf(
                    FamilyEvidenceEdgeEntity(
                        campaignKey = key,
                        ownerId = targetId.value,
                        targetId = "npc_sibling",
                        source = FamilyEvidenceSource.LIVE,
                        slot = FamilyEvidenceSlot.SIBLINGS,
                        role = FamilyEdgeRole.BROTHER,
                        observedDay = 10,
                    ),
                ),
            )

            val journal = overviewService.journal(key, 1L, targetId)
            val partners = journal.lookup!!.rows.map { it.partner.heroId.value }
            assertEquals(
                listOf(
                    "npc_spouse",
                    "npc_hostile",
                    "npc_sibling",
                    "npc_close",
                    "npc_friend",
                    playerId.value,
                    "npc_rival_a",
                    "npc_rival_b",
                ),
                partners,
            )
            val hostileRow = journal.lookup!!.rows.first { it.partner.heroId.value == "npc_hostile" }
            assertEquals(listOf(LookupFactCode.HOSTILE), hostileRow.facts.map { it.code })
            assertEquals(-193, hostileRow.score!!.metrics.total)
            assertEquals(RelationLevel.GRUDGE, hostileRow.score!!.relationLevel)

            // Promoting Player <-> Target to SWORN_BOND moves Player into Tier 0 ordered by |score| alongside NPC bonds
            db.relationshipDao().upsert(
                RelationshipEntity(
                    campaignKey = key,
                    heroAId = targetId.value,
                    heroBId = playerId.value,
                    gameDay = 11,
                    favor = 1100,
                    favorBToA = 1100,
                    stageAToB = RelationStage.BROTHER,
                    stageBToA = RelationStage.BROTHER,
                ),
            )
            db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = key,
                    heroAId = minOf(targetId.value, playerId.value),
                    heroBId = maxOf(targetId.value, playerId.value),
                    bondType = BondType.SWORN_BOND,
                    status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.NATIVE,
                    startedDay = 11,
                ),
            )
            val promotedPartners = overviewService.journal(key, 1L, targetId).lookup!!.rows.map { it.partner.heroId.value }
            assertEquals(
                listOf(
                    playerId.value,
                    "npc_spouse",
                    "npc_hostile",
                    "npc_sibling",
                    "npc_close",
                    "npc_friend",
                    "npc_rival_a",
                    "npc_rival_b",
                ),
                promotedPartners,
            )

            // Self lookup (heroId == playerId) orders by major bonds first, then score descending
            db.relationshipDao().upsertAll(
                listOf(
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = playerId.value,
                        heroBId = "npc_close",
                        gameDay = 10,
                        favor = 800,
                        favorBToA = 800,
                        stageAToB = RelationStage.GOOD_FRIEND,
                        stageBToA = RelationStage.GOOD_FRIEND,
                    ),
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = playerId.value,
                        heroBId = "npc_spouse",
                        gameDay = 10,
                        favor = 600,
                        favorBToA = 600,
                        stageAToB = RelationStage.COUPLE,
                        stageBToA = RelationStage.COUPLE,
                    ),
                ),
            )
            db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = key,
                    heroAId = minOf(playerId.value, "npc_spouse"),
                    heroBId = maxOf(playerId.value, "npc_spouse"),
                    bondType = BondType.SPOUSE,
                    status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.NATIVE,
                    startedDay = 10,
                ),
            )
            val selfJournal = overviewService.journal(key, 1L, playerId)
            assertEquals(
                listOf(targetId.value, "npc_spouse", "npc_close"),
                selfJournal.lookup!!.rows.map { it.partner.heroId.value },
            )
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun journalSupportsCustomLimitAndCategoryFilter() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-social-overview-filter-test").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)

        try {
            val tx = RoomTransactionRunner(db)
            val sessionService = SessionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
                bridgeSessionDao = db.bridgeSessionDao(),
            )
            val overviewService = SocialOverviewService(
                sessionService = sessionService,
                bridgeSessionDao = db.bridgeSessionDao(),
                relationshipDao = db.relationshipDao(),
                memoryDao = db.memoryDao(),
                transactionRunner = tx,
                playerCrushDao = db.playerCrushDao(),
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val sync = sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(playerId, ScenarioId("s190"), "Player", 160),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(playerId, "Player"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey.value

            for (i in 1..65) {
                val category = when {
                    i % 5 == 0 -> MemoryCategory.CONFLICT
                    i % 7 == 0 -> MemoryCategory.BATTLE
                    else -> MemoryCategory.SOCIAL
                }
                val id = db.memoryDao().insert(
                    MemoryEntity(
                        campaignKey = key,
                        gameDay = 100 + i,
                        source = MemorySource.MOD_SIMULATION,
                        category = category,
                        content = "event-$i-${category.name}",
                    ),
                )
                db.memoryDao().insertParticipants(
                    listOf(MemoryParticipantEntity(id, targetId.value, ParticipantRole.PRIMARY)),
                )
            }

            // Default limit stays 50; higher limit returns all 65 events for the hero.
            assertEquals(50, overviewService.journal(key, 1L, targetId).recentEvents.size)
            assertEquals(65, overviewService.journal(key, 1L, targetId, limit = 200).recentEvents.size)

            // Category filter returns only matching category (13 multiples of 5 in 1..65).
            val conflicts = overviewService.journal(key, 1L, targetId, limit = 200, category = MemoryCategory.CONFLICT)
            assertEquals(13, conflicts.recentEvents.size)
            assertTrue(conflicts.recentEvents.all { it.category == MemoryCategory.CONFLICT.name })

            // Campaign-wide category filter (battle: multiples of 7 excluding multiples of 5 -> 8 items).
            val battles = overviewService.journal(key, 1L, null, limit = 200, category = MemoryCategory.BATTLE)
            assertEquals(8, battles.recentEvents.size)
            assertTrue(battles.recentEvents.all { it.category == MemoryCategory.BATTLE.name })
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun journalResolvesDirectedBloodRolesFromViewerPerspectiveIncludingDeceasedParent() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-social-overview-directed-roles-test").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)

        try {
            val tx = RoomTransactionRunner(db)
            val sessionService = SessionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
                bridgeSessionDao = db.bridgeSessionDao(),
            )
            val overviewService = SocialOverviewService(
                sessionService = sessionService,
                bridgeSessionDao = db.bridgeSessionDao(),
                relationshipDao = db.relationshipDao(),
                memoryDao = db.memoryDao(),
                transactionRunner = tx,
                playerCrushDao = db.playerCrushDao(),
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val sync = sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(playerId, ScenarioId("s195"), "Player", 195),
                    currentDate = GameDate(195, 6, 10),
                    playerHero = HeroRef(playerId, "Player"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey.value
            val sunCe = HeroId("hero_sunce")
            val sunJian = HeroId("hero_sunjian")
            val wuYi = HeroId("hero_wuyi")
            val sunShi = HeroId("hero_sunshi")

            db.relationshipDao().upsertAll(
                listOf(
                    RelationshipEntity(campaignKey = key, heroAId = sunCe.value, heroBId = sunJian.value, gameDay = 10),
                    RelationshipEntity(campaignKey = key, heroAId = sunCe.value, heroBId = wuYi.value, gameDay = 10),
                    RelationshipEntity(campaignKey = key, heroAId = sunCe.value, heroBId = sunShi.value, gameDay = 10),
                ),
            )
            db.heroDirectoryDao().insertAll(
                listOf(
                    HeroDirectoryEntity(campaignKey = key, heroId = sunCe.value, name = "Sun Ce", status = LookupPartnerStatus.ACTIVE, observedDay = 1),
                    HeroDirectoryEntity(campaignKey = key, heroId = sunJian.value, name = "Sun Jian", status = LookupPartnerStatus.DECEASED, observedDay = 1),
                    HeroDirectoryEntity(campaignKey = key, heroId = wuYi.value, name = "Wu Yi", status = LookupPartnerStatus.ACTIVE, observedDay = 1),
                    HeroDirectoryEntity(campaignKey = key, heroId = sunShi.value, name = "Sun Shi", status = LookupPartnerStatus.ACTIVE, observedDay = 1),
                ),
            )
            // Directed family_evidence_edges distinguish Father, Mother, and Child per viewer perspective.
            db.familyEvidenceDao().insertEdges(
                listOf(
                    FamilyEvidenceEdgeEntity(campaignKey = key, ownerId = sunCe.value, targetId = sunJian.value, source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
                    FamilyEvidenceEdgeEntity(campaignKey = key, ownerId = sunCe.value, targetId = wuYi.value, source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.MOTHERS, role = FamilyEdgeRole.MOTHER, observedDay = 1),
                    FamilyEvidenceEdgeEntity(campaignKey = key, ownerId = sunCe.value, targetId = sunShi.value, source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.CHILDREN, role = FamilyEdgeRole.CHILD, observedDay = 1),
                    FamilyEvidenceEdgeEntity(campaignKey = key, ownerId = wuYi.value, targetId = sunCe.value, source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.CHILDREN, role = FamilyEdgeRole.CHILD, observedDay = 1),
                ),
            )

            val sunCeView = overviewService.journal(key, 1L, sunCe).lookup!!.rows.associate {
                it.partner.heroId to it.facts.first().code
            }
            assertEquals(LookupFactCode.FATHER, sunCeView[sunJian])
            assertEquals(LookupFactCode.MOTHER, sunCeView[wuYi])
            assertEquals(LookupFactCode.CHILD, sunCeView[sunShi])

            val wuYiView = overviewService.journal(key, 1L, wuYi).lookup!!.rows.associate {
                it.partner.heroId to it.facts.first().code
            }
            assertEquals(LookupFactCode.CHILD, wuYiView[sunCe])
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun setCrushRejectsSpecialRelationsAllowsUnmarkAndDayTickSweepsLegacyCrushes() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-crush-guard-test").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)

        try {
            val tx = RoomTransactionRunner(db)
            val sessionService = SessionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
                bridgeSessionDao = db.bridgeSessionDao(),
            )
            val overviewService = SocialOverviewService(
                sessionService = sessionService,
                bridgeSessionDao = db.bridgeSessionDao(),
                relationshipDao = db.relationshipDao(),
                memoryDao = db.memoryDao(),
                transactionRunner = tx,
                playerCrushDao = db.playerCrushDao(),
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val ingestionService = GameEventProcessor(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                battleBondProcessor = BattleBondProcessor(random = Random(1)),
                dailySocialProcessor = DailySocialProcessor(random = Random(1)),
                monthlyDecayProcessor = MonthlyDecayProcessor(),
                transactionRunner = tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                playerCrushDao = db.playerCrushDao(),
                bondEvidenceDao = db.bondEvidenceDao(),
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
            )

            val sync = sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(playerId, ScenarioId("s190"), "Player", 160),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(playerId, "Player"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey.value
            val swornId = HeroId("hero_sworn")
            val motherId = HeroId("hero_mother")
            val friendId = HeroId("hero_friend")
            db.bridgeSessionDao().upsert(
                db.bridgeSessionDao().requireSession(1L, key).copy(
                    latestRosterJson = ContractJson.encodeToString(
                        mapOf(
                            playerId.value to "Player",
                            swornId.value to "Sworn",
                            motherId.value to "Mother",
                            friendId.value to "Friend",
                        ),
                    ),
                ),
            )

            val swornPair = HeroPair.of(playerId, swornId)
            val friendPair = HeroPair.of(playerId, friendId)
            db.relationshipDao().upsertAll(
                listOf(
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = swornPair.heroA.value,
                        heroBId = swornPair.heroB.value,
                        gameDay = 10,
                        favor = 1100,
                        favorBToA = 1100,
                        stageAToB = RelationStage.BROTHER,
                        stageBToA = RelationStage.BROTHER,
                    ),
                    RelationshipEntity(
                        campaignKey = key,
                        heroAId = friendPair.heroA.value,
                        heroBId = friendPair.heroB.value,
                        gameDay = 10,
                        favor = 350,
                        favorBToA = 350,
                        stageAToB = RelationStage.FRIEND,
                        stageBToA = RelationStage.FRIEND,
                    ),
                ),
            )
            db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = key,
                    heroAId = swornPair.heroA.value,
                    heroBId = swornPair.heroB.value,
                    bondType = BondType.SWORN_BOND,
                    status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.NATIVE,
                    startedDay = 10,
                ),
            )
            db.familyEvidenceDao().insertEdges(
                listOf(
                    FamilyEvidenceEdgeEntity(
                        campaignKey = key,
                        ownerId = playerId.value,
                        targetId = motherId.value,
                        source = FamilyEvidenceSource.LIVE,
                        slot = FamilyEvidenceSlot.MOTHERS,
                        role = FamilyEdgeRole.MOTHER,
                        observedDay = 1,
                    ),
                ),
            )

            // Cannot mark sworn sibling or blood relative (even if ENDED/deceased) as crush.
            assertEquals(null, overviewService.setCrush(key, 1L, swornId, true))
            assertEquals(null, overviewService.setCrush(key, 1L, motherId, true))
            // Regular friend can be marked.
            val markedFriend = overviewService.setCrush(key, 1L, friendId, true)
            assertEquals(listOf(friendId), markedFriend?.crushHeroIds)

            // Simulate legacy DB rows marked before the guard existed: unmark must still work,
            // and DayTick reconcile must automatically sweep remaining special-relation crushes.
            db.playerCrushDao().upsert(PlayerCrushEntity(key, swornId.value, 1_000L))
            db.playerCrushDao().upsert(PlayerCrushEntity(key, motherId.value, 1_001L))
            val unmarkedMother = overviewService.setCrush(key, 1L, motherId, false)
            assertEquals(false, unmarkedMother?.isCrush)

            ingestionService.process(
                BridgeSendEventsRequest(
                    campaignKey = sync.campaignKey,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 3, 2),
                            heroes = listOf(
                                HeroSnapshot(playerId, "Player"),
                                HeroSnapshot(swornId, "Sworn"),
                                HeroSnapshot(friendId, "Friend"),
                            ),
                        ),
                    ),
                    sessionEpoch = 1L,
                    batchSequence = 1L,
                ),
            )
            val remaining = overviewService.crushes(key, 1L).crushHeroIds
            assertEquals(listOf(friendId), remaining)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun t11_t12_lookupCapsExtendedKinAtBestFriendWhileUnrelatedControlKeepsBonded() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-social-overview-cap-test").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val sessionService = SessionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
                bridgeSessionDao = db.bridgeSessionDao(),
            )
            val overviewService = SocialOverviewService(
                sessionService = sessionService,
                bridgeSessionDao = db.bridgeSessionDao(),
                relationshipDao = db.relationshipDao(),
                memoryDao = db.memoryDao(),
                transactionRunner = tx,
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
            )
            val sync = sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(playerId, ScenarioId("s190"), "Player", 160),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(playerId, "Player"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey.value
            val heroA = HeroId("hero_a")
            val cousin = HeroId("hero_cousin")
            val unrelated = HeroId("hero_unrelated")
            db.bridgeSessionDao().upsert(
                db.bridgeSessionDao().requireSession(1L, key).copy(
                    latestRosterJson = ContractJson.encodeToString(
                        mapOf(
                            playerId.value to "Player",
                            heroA.value to "Hero A",
                            cousin.value to "Cousin",
                            unrelated.value to "Unrelated",
                        ),
                    ),
                ),
            )

            // Confirmed first-cousin path between hero_a and hero_cousin.
            db.familyEvidenceDao().insertEdges(
                listOf(
                    FamilyEvidenceEdgeEntity(campaignKey = key, ownerId = heroA.value, targetId = "p1", source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
                    FamilyEvidenceEdgeEntity(campaignKey = key, ownerId = cousin.value, targetId = "p2", source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
                    FamilyEvidenceEdgeEntity(campaignKey = key, ownerId = "p1", targetId = "gp", source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
                    FamilyEvidenceEdgeEntity(campaignKey = key, ownerId = "p2", targetId = "gp", source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
                ),
            )
            db.relationshipDao().upsertAll(
                listOf(
                    RelationshipEntity(campaignKey = key, heroAId = heroA.value, heroBId = cousin.value, gameDay = 10, favor = 1500, favorBToA = 1500, stageAToB = RelationStage.BEST_FRIEND, stageBToA = RelationStage.BEST_FRIEND),
                    RelationshipEntity(campaignKey = key, heroAId = heroA.value, heroBId = unrelated.value, gameDay = 10, favor = 1500, favorBToA = 1500, stageAToB = RelationStage.BEST_FRIEND, stageBToA = RelationStage.BEST_FRIEND),
                ),
            )
            val byPartner = overviewService.journal(key, 1L, heroA).lookup!!.rows.associateBy {
                it.partner.heroId
            }
            assertEquals(RelationLevel.BEST_FRIEND, byPartner.getValue(cousin).score!!.relationLevel)
            assertEquals(RelationLevel.BONDED, byPartner.getValue(unrelated).score!!.relationLevel)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun lookupRejectsCuratedCousinsWhenScenarioClanContradictsAnchors() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-social-overview-cap-test").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val sessionService = SessionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
                bridgeSessionDao = db.bridgeSessionDao(),
            )
            val overviewService = SocialOverviewService(
                sessionService = sessionService,
                bridgeSessionDao = db.bridgeSessionDao(),
                relationshipDao = db.relationshipDao(),
                memoryDao = db.memoryDao(),
                transactionRunner = tx,
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                scenarioProfileProvider = { _, _, _ -> CaoTestData.verifiedCaoProfile() },
            )
            val sync = sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(playerId, ScenarioId("S10102"), "Player", 160),
                    currentDate = GameDate(190, 3, 1),
                    playerHero = HeroRef(playerId, "Player"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync.campaignKey.value
            val cao = HeroId(CaoTestData.CAO_CAO_ID)
            val ren = HeroId(CaoTestData.CAO_REN_ID)
            db.bridgeSessionDao().upsert(
                db.bridgeSessionDao().requireSession(1L, key).copy(
                    latestRosterJson = ContractJson.encodeToString(
                        mapOf(playerId.value to "Player", cao.value to "Cao Cao", ren.value to "Cao Ren"),
                    ),
                ),
            )
            db.familyEvidenceDao().insertEdges(CaoTestData.vanillaCaoAnchorEdges(key))
            db.relationshipDao().upsertAll(listOf(
                RelationshipEntity(
                    campaignKey = key, heroAId = cao.value, heroBId = ren.value, gameDay = 1,
                    favor = 1500, favorBToA = 1500,
                    stageAToB = RelationStage.BEST_FRIEND, stageBToA = RelationStage.BEST_FRIEND,
                ),
            ))
            suspend fun level() = overviewService.journal(key, 1L, cao).lookup!!.rows
                .first { it.partner.heroId == ren }.score!!.relationLevel
            assertEquals(RelationLevel.BEST_FRIEND, level())

            val dao = db.organizationEvidenceDao()
            val coverage = OrganizationEvidenceCoverageEntity(
                campaignKey = key, organizationScope = OrganizationScope.CLAN,
                organizationId = CaoTestData.CAO_GENTRY_ID,
                source = OrganizationEvidenceSource.SCENARIO, slot = OrganizationEvidenceSlot.CLAN_MEMBERS,
                status = EvidenceCoverageStatus.EMPTY, observedDay = 1,
            )
            dao.insertCoverage(listOf(coverage))
            assertEquals(RelationLevel.BONDED, level())

            val (missing, others) = CaoTestData.vanillaCaoClanEdges(key).partition { it.heroId == ren.value }
            dao.insertEdges(others)
            dao.insertCoverage(listOf(coverage.copy(status = EvidenceCoverageStatus.PRESENT, observedDay = 2)))
            assertEquals(RelationLevel.BONDED, level())
            dao.insertEdges(missing)
            assertEquals(RelationLevel.BEST_FRIEND, level())
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
