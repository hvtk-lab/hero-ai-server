package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.BridgeAckCommandsRequest
import io.github.hvtklab.heroai.contract.command.PromptPlayerChoiceCommand
import io.github.hvtklab.heroai.contract.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.event.BattleEndedEvent
import io.github.hvtklab.heroai.contract.event.BattleSide
import io.github.hvtklab.heroai.contract.command.BondRepairResult
import io.github.hvtklab.heroai.contract.command.BondRepairStatus
import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.event.PlayerDecisionEvent
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.hero.HeroStats
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.session.ServerSyncSessionResponse
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ProvinceId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MonthlyMajorEventsProcessor
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.infra.database.entity.PendingChoiceEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.server.infra.database.HeroAiDatabase
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class EventToCommandFlowTest {
    @Test
    fun ingestsBattleUpdatesDynamicCompatWithCapPollsAcksAndSoftRewinds() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-flow-test").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)

        try {
            val tx = RoomTransactionRunner(db)
            val sessionService = SessionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
            )
            var cmdSeq = 0
            val eventService = GameEventProcessor(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                battleBondProcessor = BattleBondProcessor(
                    random = Random(99),
                    nextCommandId = { CommandId("cmd-${++cmdSeq}") },
                ),
                dailySocialProcessor = DailySocialProcessor(
                    random = Random(99),
                    nextCommandId = { CommandId("cmd-${++cmdSeq}") },
                ),
                monthlyDecayProcessor = MonthlyDecayProcessor(
                    nextCommandId = { CommandId("cmd-${++cmdSeq}") },
                ),
                transactionRunner = tx,
            )
            val commandQueueService = CommandQueueService(
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
            )

            val campaignRef = CampaignRef(
                playerId = HeroId("hero_caocao"),
                scenarioId = ScenarioId("scenario_190"),
                playerName = "Cao Cao",
                birthYear = 155,
            )
            val sync1 = sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = campaignRef,
                    currentDate = GameDate(190, 5, 1),
                    playerHero = HeroRef(HeroId("hero_caocao"), "Cao Cao"),
                ),
            )

            // 7 consecutive wins with the same pair -> battleCompat capped at +18 (7 * 3 = 21 -> 18)
            repeat(7) { idx ->
                val result = eventService.process(
                    BridgeSendEventsRequest(
                        campaignKey = sync1.campaignKey,
                        events = listOf(
                            BattleEndedEvent(
                                date = GameDate(190, 5, idx + 1),
                                cityId = CityId("city_guandu"),
                                cityName = "Guandu",
                                sides = listOf(BattleSide(won = true, participantIds = listOf(HeroId("hero_caocao"), HeroId("hero_xiahou")))),
                            ),
                        ),
                    ),
                )
                assertEquals(EventIngestionResult.Accepted(processedEvents = 1, queuedCommands = 2), result)
            }

            // Verify memory & FTS5
            val ftsMatches = db.memoryDao().searchActiveFts(sync1.campaignKey.value, "Guandu")
            assertEquals(7, ftsMatches.size)

            // Verify social pair updated with capped battleCompat = 18
            val pairs = db.relationshipDao().findActiveByCampaign(sync1.campaignKey.value)
            assertEquals(1, pairs.size)
            assertTrue(pairs.single().totalRelationPoints > 0)
            assertEquals(18, pairs.single().battleCompat)

            // Poll returns 14 commands; ack removes them; second poll is empty
            val batch1 = commandQueueService.poll(sync1.campaignKey)
            assertEquals(14, batch1.commands.size)
            assertIs<AdjustRelationMetricsCommand>(batch1.commands[0])
            assertIs<ShowNotificationCommand>(batch1.commands[1])

            val acked = commandQueueService.ack(
                BridgeAckCommandsRequest(
                    campaignKey = sync1.campaignKey,
                    commandIds = batch1.commands.map { it.commandId },
                ),
            )
            assertEquals(14, acked)
            assertTrue(commandQueueService.poll(sync1.campaignKey).commands.isEmpty())

            // Advance to future date and ingest another battle without acking yet
            sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = campaignRef,
                    currentDate = GameDate(190, 8, 10),
                    playerHero = HeroRef(HeroId("hero_caocao"), "Cao Cao"),
                ),
            )
            eventService.process(
                BridgeSendEventsRequest(
                    campaignKey = sync1.campaignKey,
                    events = listOf(
                        BattleEndedEvent(
                            date = GameDate(190, 8, 10),
                            cityId = CityId("city_chibi"),
                            cityName = "Chibi",
                            sides = listOf(BattleSide(won = false, participantIds = listOf(HeroId("hero_caocao"), HeroId("hero_xunyu")))),
                        ),
                    ),
                ),
            )

            // Rewind before month 8 -> Chibi memory, social pair, and pending commands are soft-reverted
            val rewind = sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = campaignRef,
                    currentDate = GameDate(190, 6, 1),
                    playerHero = HeroRef(HeroId("hero_caocao"), "Cao Cao"),
                ),
            )
            assertEquals(GameDate(190, 8, 10).gameDay, rewind.rewoundFromDay)
            assertTrue(commandQueueService.poll(sync1.campaignKey).commands.isEmpty())
            assertEquals(1, db.relationshipDao().findActiveByCampaign(sync1.campaignKey.value).size)
            assertEquals(7L, db.memoryDao().countActiveByCampaign(sync1.campaignKey.value))

            // DayTick +7 days triggers weekly province social interaction
            val prov = ProvinceId("prov_yan")
            val dayTickAck = eventService.process(
                BridgeSendEventsRequest(
                    campaignKey = sync1.campaignKey,
                    events = listOf(
                        DayTickEvent(
                            date = GameDate(190, 6, 8),
                            heroes = listOf(
                                HeroSnapshot(heroId = HeroId("hero_caocao"), name = "Cao Cao", provinceId = prov),
                                HeroSnapshot(heroId = HeroId("hero_xiahou"), name = "Xiahou Dun", provinceId = prov),
                            ),
                        ),
                    ),
                ),
            ) as EventIngestionResult.Accepted
            assertEquals(1, dayTickAck.processedEvents)
            assertTrue(dayTickAck.queuedCommands >= 1)
            assertTrue(commandQueueService.poll(sync1.campaignKey).commands.isNotEmpty())
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun catchesUpMissedSevenDaySocialStepsWhenDayTickSkipsDays() = withJump {
        val startDate = GameDate(190, 6, 1)
        val afterJump = db.campaignDao().findByKey(sync.campaignKey.value)!!
        assertEquals(startDate.gameDay + 14, afterJump.lastSocialGameDay)
        val jumpMemories = db.memoryDao().findActiveByCampaign(sync.campaignKey.value)
            .map { it.gameDay }
            .sorted()
        assertEquals(listOf(startDate.gameDay + 7, startDate.gameDay + 14), jumpMemories)

        // Follow-up +4 days (190-06-22 = +21 from start) triggers the next 7-day step at +21
        eventService.process(
            BridgeSendEventsRequest(
                campaignKey = sync.campaignKey,
                events = listOf(DayTickEvent(date = GameDate(190, 6, 22), heroes = heroes)),
            ),
        )
        val afterFollowUp = db.campaignDao().findByKey(sync.campaignKey.value)!!
        assertEquals(startDate.gameDay + 21, afterFollowUp.lastSocialGameDay)
        val allMemories = db.memoryDao().findActiveByCampaign(sync.campaignKey.value)
            .map { it.gameDay }
            .sorted()
        assertEquals(listOf(startDate.gameDay + 7, startDate.gameDay + 14, startDate.gameDay + 21), allMemories)
    }

    @Test
    fun catchUpDeltasSurviveDestinationSnapshot() = withJump {
        val queue = CommandQueueService(db.pendingCommandDao(), RoomTransactionRunner(db))
        val adjustments = queue.poll(sync.campaignKey).commands.filterIsInstance<AdjustRelationMetricsCommand>()
        assertEquals(2, adjustments.size)
        val active = db.relationshipDao().findActiveByCampaign(sync.campaignKey.value).single()
        assertEquals(100 + adjustments.sumOf { it.delta.favor }, active.favor)
        assertEquals(GameDate(190, 6, 15).gameDay, active.lastInteractionDay)
    }

    @Test
    fun rewindBeforeJumpDiscardsCatchUpEffects() = withJump {
        val key = sync.campaignKey.value
        val pending = db.pendingCommandDao().findUnacked(key)
        val destination = GameDate(190, 6, 18).gameDay
        assertTrue(pending.size > 1)
        assertEquals(1, db.pendingCommandDao().markAcked(key, listOf(pending.first().commandId), destination))
        sessions.syncSession(
            BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                campaign = campaign,
                currentDate = GameDate(190, 6, 11),
                playerHero = HeroRef(campaign.playerId, "Cao Cao"),
            ),
        )
        assertTrue(db.relationshipDao().findActiveByCampaign(key).isEmpty())
        assertTrue(db.memoryDao().findActiveByCampaign(key).isEmpty())
        assertTrue(db.pendingCommandDao().findUnacked(key).isEmpty())
    }

    private class Jump(
        val db: HeroAiDatabase,
        val sessions: SessionService,
        val eventService: GameEventProcessor,
        val campaign: CampaignRef,
        val sync: ServerSyncSessionResponse,
        val heroes: List<HeroSnapshot>,
    )

    private fun withJump(verify: suspend Jump.() -> Unit) = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-catchup-test").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)

        try {
            val tx = RoomTransactionRunner(db)
            val sessionService = SessionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
            )
            var cmdSeq = 0
            val eventService = GameEventProcessor(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                battleBondProcessor = BattleBondProcessor(
                    random = Random(99),
                    nextCommandId = { CommandId("cmd-${++cmdSeq}") },
                ),
                dailySocialProcessor = DailySocialProcessor(
                    random = Random(99),
                    nextCommandId = { CommandId("cmd-${++cmdSeq}") },
                ),
                monthlyDecayProcessor = MonthlyDecayProcessor(
                    nextCommandId = { CommandId("cmd-${++cmdSeq}") },
                ),
                transactionRunner = tx,
            )

            val campaignRef = CampaignRef(
                playerId = HeroId("hero_caocao"),
                scenarioId = ScenarioId("scenario_190"),
                playerName = "Cao Cao",
                birthYear = 155,
            )
            val startDate = GameDate(190, 6, 1)
            val sync = sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = campaignRef,
                    currentDate = startDate,
                    playerHero = HeroRef(HeroId("hero_caocao"), "Cao Cao"),
                ),
            )

            val prov = ProvinceId("prov_yan")
            val heroes = listOf(
                HeroSnapshot(heroId = HeroId("hero_caocao"), name = "Cao Cao", provinceId = prov),
                HeroSnapshot(
                    heroId = HeroId("hero_xiahou"),
                    name = "Xiahou Dun",
                    provinceId = prov,
                    nativePlayerMetrics = RelationMetrics(favor = 100),
                ),
            )

            // Jump +17 days (190-06-18): catches up +7 (06-08) and +14 (06-15), keeping phase at +14
            eventService.process(
                BridgeSendEventsRequest(
                    campaignKey = sync.campaignKey,
                    events = listOf(DayTickEvent(date = GameDate(190, 6, 18), heroes = heroes)),
                ),
            )
            Jump(db, sessionService, eventService, campaignRef, sync, heroes).verify()
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun withdrawsOnDisputeInSameBatchIgnoresReplayAllowsFreshOfferAndRewindsCleanly() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-68-flow").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val sessionService = SessionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
                pendingChoiceDao = db.pendingChoiceDao(),
                bridgeSessionDao = db.bridgeSessionDao(),
                bondEvidenceDao = db.bondEvidenceDao(),
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
            )
            var cmdSeq = 0
            val eventService = GameEventProcessor(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                battleBondProcessor = BattleBondProcessor(random = Random(7), nextCommandId = { CommandId("cmd-${++cmdSeq}") }),
                dailySocialProcessor = DailySocialProcessor(random = Random(7), nextCommandId = { CommandId("cmd-${++cmdSeq}") }),
                monthlyDecayProcessor = MonthlyDecayProcessor(nextCommandId = { CommandId("cmd-${++cmdSeq}") }),
                monthlyMajorEventsProcessor = MonthlyMajorEventsProcessor(random = Random(7), nextCommandId = { CommandId("cmd-${++cmdSeq}") }),
                transactionRunner = tx,
                pendingChoiceDao = db.pendingChoiceDao(),
                bridgeSessionDao = db.bridgeSessionDao(),
                bondEvidenceDao = db.bondEvidenceDao(),
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                nextCommandId = { CommandId("cmd-${++cmdSeq}") },
            )

            val player = HeroId("h_player")
            val partner = HeroId("h_partner")
            val spouse = HeroId("h_spouse")
            val faction = FactionId("f_wei")
            val day100 = GameDate(195, 5, 1)
            val day101 = GameDate(195, 5, 2)
            val day102 = GameDate(195, 5, 3)
            val laterMonth = GameDate(195, 12, 1)

            val campA = CampaignRef(player, ScenarioId("S10102"), "Player", 160, branchId = "A")
            val campB = CampaignRef(player, ScenarioId("S10102"), "Player", 160, branchId = "B")
            val keyA = sessionService.syncSession(BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = campA, currentDate = day100, playerHero = HeroRef(player, "Player"), sessionEpoch = 1)).campaignKey

            // Seed high mutual points for partner proposal and an existing marriage that must survive every step.
            val partnerPair = HeroPair.of(player, partner)
            val spousePair = HeroPair.of(player, spouse)
            db.relationshipDao().upsert(
                RelationshipEntity(
                    campaignKey = keyA.value,
                    heroAId = partnerPair.heroA.value,
                    heroBId = partnerPair.heroB.value,
                    gameDay = day100.gameDay - 1,
                    favor = 1300,
                    favorBToA = 1300,
                    battleCompat = 9,
                    socialCompat = 9,
                ),
            )
            db.relationshipDao().upsert(
                RelationshipEntity(
                    campaignKey = keyA.value,
                    heroAId = spousePair.heroA.value,
                    heroBId = spousePair.heroB.value,
                    gameDay = day100.gameDay - 1,
                    favor = 1200,
                    favorBToA = 1200,
                ),
            )
            db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = keyA.value,
                    heroAId = spousePair.heroA.value,
                    heroBId = spousePair.heroB.value,
                    bondType = BondType.SPOUSE,
                    status = SocialBondStatus.ACTIVE,
                    source = SocialBondSource.NATIVE,
                    startedDay = day100.gameDay - 1,
                ),
            )
            // Make sure day100 triggers monthly processing.
            db.campaignDao().upsert(
                db.campaignDao().findByKey(keyA.value)!!.copy(lastDecayMonthIndex = day100.inWholeMonths - 1),
            )

            val baseHeroes = listOf(
                HeroSnapshot(player, "Player", factionId = faction, gender = HeroGender.MALE, age = 25, stats = HeroStats(charm = 90), traits = listOf("LikeWine")),
                HeroSnapshot(
                    partner, "Partner", factionId = faction, gender = HeroGender.MALE, age = 25,
                    stats = HeroStats(charm = 90), traits = listOf("LikeWine"),
                    nativePlayerMetrics = RelationMetrics(favor = 1300),
                    nativeSocial = NativeSocialSnapshot(
                        scenarioFamily = NativeFamilySnapshot(fathers = setOf(HeroId("p_partner"))),
                    ),
                ),
                HeroSnapshot(spouse, "Spouse", factionId = faction, gender = HeroGender.FEMALE, age = 24, stats = HeroStats(charm = 90)),
            )

            // Day 100: issue proposal with choice open.
            eventService.process(
                BridgeSendEventsRequest(
                    campaignKey = keyA,
                    events = listOf(DayTickEvent(day100, baseHeroes)),
                    sessionEpoch = 1,
                    batchSequence = 1,
                ),
            )
            val day100Choice = db.pendingChoiceDao().findActiveUnresolved(keyA.value).single()
            val originalCmdId = day100Choice.commandId
            assertEquals(1, db.pendingCommandDao().findUnacked(keyA.value).count { it.commandId == originalCmdId })

            // Day 101: deliver disputed grandparent link followed by acceptance in the SAME batch.
            val disputedHeroes = listOf(
                HeroSnapshot(
                    player, "Player", factionId = faction, gender = HeroGender.MALE, age = 25,
                    stats = HeroStats(charm = 90), traits = listOf("LikeWine"),
                    nativeSocial = NativeSocialSnapshot(
                        liveFamily = NativeFamilySnapshot(fathers = setOf(HeroId("p_player"))),
                    ),
                ),
                HeroSnapshot(
                    partner, "Partner", factionId = faction, gender = HeroGender.MALE, age = 25,
                    stats = HeroStats(charm = 90), traits = listOf("LikeWine"),
                    nativePlayerMetrics = RelationMetrics(favor = 1300),
                    nativeSocial = NativeSocialSnapshot(
                        scenarioFamily = NativeFamilySnapshot(fathers = setOf(HeroId("p_partner"))),
                        liveFamily = NativeFamilySnapshot(fathers = setOf(HeroId("p_player"), HeroId("p_partner_alt"))),
                    ),
                ),
                HeroSnapshot(spouse, "Spouse", factionId = faction, gender = HeroGender.FEMALE, age = 24, stats = HeroStats(charm = 90)),
            )
            val day101Batch = BridgeSendEventsRequest(
                campaignKey = keyA,
                events = listOf(
                    DayTickEvent(day101, disputedHeroes),
                    PlayerDecisionEvent(CommandId(originalCmdId), choiceIndex = 0, date = day101),
                ),
                sessionEpoch = 1,
                batchSequence = 2,
            )
            eventService.process(day101Batch)
            // Repeat delivery -> idempotent.
            eventService.process(day101Batch)

            assertTrue(db.pendingChoiceDao().findActiveUnresolved(keyA.value).isEmpty())
            assertTrue(db.pendingCommandDao().findUnacked(keyA.value).none { it.commandId == originalCmdId })
            val partnerAfter101 = db.socialBondDao().findByPair(keyA.value, partnerPair.heroA.value, partnerPair.heroB.value)
            assertTrue(partnerAfter101.none { it.status == SocialBondStatus.ACTIVE })
            // Existing marriage survives.
            assertEquals(
                BondType.SPOUSE,
                db.socialBondDao().findByPair(keyA.value, spousePair.heroA.value, spousePair.heroB.value).single { it.status == SocialBondStatus.ACTIVE }.bondType,
            )

            // Day 102: clear the dispute via complete LIVE read omitting the disputed father.
            val clearedHeroes = listOf(
                baseHeroes[0].copy(
                    nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(HeroId("p_player")))),
                ),
                baseHeroes[1].copy(
                    nativeSocial = NativeSocialSnapshot(
                        scenarioFamily = NativeFamilySnapshot(fathers = setOf(HeroId("p_partner"))),
                        liveFamily = NativeFamilySnapshot(fathers = emptySet()),
                    ),
                ),
                baseHeroes[2],
            )
            eventService.process(
                BridgeSendEventsRequest(
                    campaignKey = keyA,
                    events = listOf(DayTickEvent(day102, clearedHeroes)),
                    sessionEpoch = 1,
                    batchSequence = 3,
                ),
            )
            // Later eligible month may issue a FRESH command ID.
            eventService.process(
                BridgeSendEventsRequest(
                    campaignKey = keyA,
                    events = listOf(DayTickEvent(laterMonth, clearedHeroes)),
                    sessionEpoch = 1,
                    batchSequence = 4,
                ),
            )
            val freshChoices = db.pendingChoiceDao().findActiveUnresolved(keyA.value)
            assertEquals(1, freshChoices.size)
            assertTrue(freshChoices.single().commandId != originalCmdId, "Fresh offer must use a new command ID")

            // Old reply cannot accept the new offer.
            eventService.process(
                BridgeSendEventsRequest(
                    campaignKey = keyA,
                    events = listOf(PlayerDecisionEvent(CommandId(originalCmdId), choiceIndex = 0, date = laterMonth)),
                    sessionEpoch = 1,
                    batchSequence = 5,
                ),
            )
            assertTrue(
                db.socialBondDao().findByPair(keyA.value, partnerPair.heroA.value, partnerPair.heroB.value).none { it.status == SocialBondStatus.ACTIVE },
            )

            // Switch to campB (same hero IDs) -> completely isolated and untouched.
            val keyB = sessionService.syncSession(BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = campB, currentDate = day100, playerHero = HeroRef(player, "Player"), sessionEpoch = 2)).campaignKey
            assertTrue(db.pendingChoiceDao().findActiveUnresolved(keyB.value).isEmpty())
            assertTrue(db.familyEvidenceDao().findActiveEdgesByCampaign(keyB.value).isEmpty())

            // Rewind campA back to day100 -> original open choice and pending command return together; marriage survives.
            sessionService.syncSession(BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = campA, currentDate = day100, playerHero = HeroRef(player, "Player"), sessionEpoch = 3))
            assertEquals(listOf(originalCmdId), db.pendingChoiceDao().findActiveUnresolved(keyA.value).map { it.commandId })
            assertEquals(1, db.pendingCommandDao().findUnacked(keyA.value).count { it.commandId == originalCmdId })
            assertTrue(db.familyEvidenceDao().findEdgesAt(keyA.value, day100.gameDay).none { it.observedDay > day100.gameDay })
            assertEquals(
                BondType.SPOUSE,
                db.socialBondDao().findByPair(keyA.value, spousePair.heroA.value, spousePair.heroB.value).single { it.status == SocialBondStatus.ACTIVE }.bondType,
            )
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun replyUsesConfirmedDeathInBatchMatchingSplitBatchAndIgnoresLaterTickInReversedOrder() = runTest {
        suspend fun runScenario(
            initialRoster: List<HeroSnapshot>,
            updatedRoster: List<HeroSnapshot>,
            sameBatch: Boolean,
            reverseOrder: Boolean,
            confirmedDeath: Boolean = false,
        ): BondType? {
            val tempDir = Files.createTempDirectory("hero-ai-f4").toFile()
            val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)
            try {
                val tx = RoomTransactionRunner(db)
                val session = SessionService(
                    db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                    pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
                    bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(),
                    familyEvidenceDao = db.familyEvidenceDao(), organizationEvidenceDao = db.organizationEvidenceDao(),
                )
                var seq = 0
                val ingestion = GameEventProcessor(
                    db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                    BattleBondProcessor(random = Random(3), nextCommandId = { CommandId("c-${++seq}") }),
                    DailySocialProcessor(random = Random(3), nextCommandId = { CommandId("c-${++seq}") }),
                    MonthlyDecayProcessor(nextCommandId = { CommandId("c-${++seq}") }),
                    transactionRunner = tx,
                    pendingChoiceDao = db.pendingChoiceDao(),
                    bridgeSessionDao = db.bridgeSessionDao(),
                    bondEvidenceDao = db.bondEvidenceDao(),
                    socialBondDao = db.socialBondDao(),
                    familyEvidenceDao = db.familyEvidenceDao(),
                    organizationEvidenceDao = db.organizationEvidenceDao(),
                    nextCommandId = { CommandId("c-${++seq}") },
                )
                val player = HeroId("player")
                val npc = HeroId("npc")
                val other = HeroId("other_spouse")
                val day1 = GameDate(195, 6, 1)
                val day2 = GameDate(195, 6, 2)
                val camp = CampaignRef(player, ScenarioId("S10102"), "Player", 160)
                val key = session.syncSession(
                    BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = camp, currentDate = day1, playerHero = HeroRef(player, "Player"), sessionEpoch = 1),
                ).campaignKey

                val playerNpc = HeroPair.of(player, npc)
                val npcOther = HeroPair.of(npc, other)
                db.relationshipDao().upsert(
                    RelationshipEntity(key.value, playerNpc.heroA.value, playerNpc.heroB.value, day1.gameDay - 1, favor = 1200, favorBToA = 1200),
                )
                db.relationshipDao().upsert(
                    RelationshipEntity(key.value, npcOther.heroA.value, npcOther.heroB.value, day1.gameDay - 1, favor = 1200, favorBToA = 1200),
                )
                db.socialBondDao().insert(
                    SocialBondEntity(
                        campaignKey = key.value, heroAId = npcOther.heroA.value, heroBId = npcOther.heroB.value,
                        bondType = BondType.SPOUSE, status = SocialBondStatus.ACTIVE,
                        source = SocialBondSource.NATIVE, startedDay = day1.gameDay - 1,
                    ),
                )
                val cmdId = CommandId("cmd-marry-f4")
                db.pendingChoiceDao().upsertAll(
                    listOf(
                        PendingChoiceEntity(
                            campaignKey = key.value,
                            commandId = cmdId.value,
                            gameDay = day1.gameDay,
                            payloadJson = ContractJson.encodeToString<PendingChoiceContext>(
                                PendingChoiceContext.Proposal(cmdId, ProposalKind.MARRY, npc, "NPC", effectivePoints = 1200, totalCompat = 24),
                            ),
                        ),
                    ),
                )

                // Batch 1 establishes the persisted initial roster.
                ingestion.process(BridgeSendEventsRequest(campaignKey = key, events = listOf(DayTickEvent(day1, initialRoster)), sessionEpoch = 1, batchSequence = 1))

                val tickEvent = DayTickEvent(day2, updatedRoster, deceasedHeroIds = if (confirmedDeath) setOf(other) else null)
                val replyEvent = PlayerDecisionEvent(cmdId, choiceIndex = 0, date = day2)
                if (sameBatch) {
                    val ordered = if (reverseOrder) listOf(replyEvent, tickEvent) else listOf(tickEvent, replyEvent)
                    val batch = BridgeSendEventsRequest(campaignKey = key, events = ordered, sessionEpoch = 1, batchSequence = 2)
                    ingestion.process(batch)
                    ingestion.process(batch) // duplicate reply is idempotent
                } else {
                    ingestion.process(BridgeSendEventsRequest(campaignKey = key, events = listOf(tickEvent), sessionEpoch = 1, batchSequence = 2))
                    ingestion.process(BridgeSendEventsRequest(campaignKey = key, events = listOf(replyEvent), sessionEpoch = 1, batchSequence = 3))
                    ingestion.process(BridgeSendEventsRequest(campaignKey = key, events = listOf(replyEvent), sessionEpoch = 1, batchSequence = 4))
                }
                return db.socialBondDao().findByPair(key.value, playerNpc.heroA.value, playerNpc.heroB.value)
                    .firstOrNull { it.status == SocialBondStatus.ACTIVE }?.bondType
            } finally {
                db.close()
                tempDir.deleteRecursively()
            }
        }

        val playerHero = HeroSnapshot(HeroId("player"), "Player")
        val npcHero = HeroSnapshot(HeroId("npc"), "NPC")
        val otherHero = HeroSnapshot(HeroId("other_spouse"), "Other")
        val withOther = listOf(playerHero, npcHero, otherHero)
        val withoutOther = listOf(playerHero, npcHero)

        // Only confirmed death ends the active marriage. Roster omission alone leaves it active.
        for (sameBatch in listOf(true, false)) {
            assertEquals(null, runScenario(withOther, withoutOther, sameBatch, reverseOrder = false))
            assertEquals(
                BondType.SPOUSE,
                runScenario(withOther, withoutOther, sameBatch, reverseOrder = false, confirmedDeath = true),
            )
        }

        // Partner addition: same-batch and split-batch both reject MARRY (other living spouse present).
        assertEquals(null, runScenario(withoutOther, withOther, sameBatch = true, reverseOrder = false))
        assertEquals(null, runScenario(withoutOther, withOther, sameBatch = false, reverseOrder = false))

        // A reply before the tick cannot see the later death. An absent spouse also remains active.
        assertEquals(null, runScenario(withoutOther, withOther, sameBatch = true, reverseOrder = true))
        assertEquals(null, runScenario(withOther, withoutOther, sameBatch = true, reverseOrder = true, confirmedDeath = true))
    }

    @Test
    fun t01_t02_t03_firstImportWithSwornSiblingsProducesSingleRevokedKinshipWithoutDivorce() =
        checkKinshipRepair(BondRepairStatus.APPLIED)

    @Test
    fun refusedRepairLeavesRowsActiveAndDoesNotLoop() = checkKinshipRepair(BondRepairStatus.SKIPPED_PROTECTED)

    @Test
    fun newKinshipProofAndCompleteAbsenceCloseLocallyWithoutDivorce() = checkKinshipRepair(null)

    @Test
    fun legacyCaptureCannotAuthorizeRemoval() = checkKinshipRepair(BondRepairStatus.APPLIED, legacy = true)

    private fun checkKinshipRepair(outcome: BondRepairStatus?, legacy: Boolean = false) = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-r1-e2e").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            var seq = 0
            val session = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
                bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(), organizationEvidenceDao = db.organizationEvidenceDao(),
            )
            val ingestion = GameEventProcessor(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1), nextCommandId = { CommandId("c-${++seq}") }),
                DailySocialProcessor(random = Random(1), nextCommandId = { CommandId("c-${++seq}") }),
                MonthlyDecayProcessor(nextCommandId = { CommandId("c-${++seq}") }),
                transactionRunner = tx,
                pendingChoiceDao = db.pendingChoiceDao(),
                bridgeSessionDao = db.bridgeSessionDao(),
                bondEvidenceDao = db.bondEvidenceDao(),
                socialBondDao = db.socialBondDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(),
                nextCommandId = { CommandId("c-${++seq}") },
            )
            val queue = CommandQueueService(
                db.pendingCommandDao(), tx, db.bridgeSessionDao(), db.campaignDao(),
                socialBonds = db.socialBondDao(), relationships = db.relationshipDao(),
            )
            val player = HeroId("player")
            val sibA = HeroId("sib_a")
            val sibB = HeroId("sib_b")
            val father = HeroId("p_shared_father")
            val day1 = GameDate(195, 6, 1)
            val day2 = GameDate(195, 6, 2)
            val day3 = GameDate(195, 6, 3)
            val camp = CampaignRef(player, ScenarioId("S10102"), "Player", 160)
            val key = session.syncSession(BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = camp, currentDate = day1, playerHero = HeroRef(player, "Player"), sessionEpoch = 1)).campaignKey

            // Shared confirmed father with NO direct sibling label; concurrent SWORN_BOND in bonds.
            val swornRoster = listOf(
                HeroSnapshot(player, "Player", gender = HeroGender.MALE),
                HeroSnapshot(
                    sibA, "Sib A", gender = HeroGender.MALE,
                    historicalAffinity = mapOf(sibB to 6),
                    nativeSocial = NativeSocialSnapshot(
                        bonds = NativeBondSnapshot(sworn = setOf(sibB), romance = emptyMap(), spouse = emptySet()),
                        liveFamily = NativeFamilySnapshot(fathers = setOf(father)),
                    ),
                ),
                HeroSnapshot(
                    sibB, "Sib B", gender = HeroGender.FEMALE,
                    historicalAffinity = mapOf(sibA to 6),
                    nativeSocial = NativeSocialSnapshot(
                        bonds = NativeBondSnapshot(sworn = setOf(sibA), romance = emptyMap(), spouse = emptySet()),
                        liveFamily = NativeFamilySnapshot(fathers = setOf(father)),
                    ),
                ),
            )
            val clean = swornRoster.map { hero ->
                hero.copy(nativeSocial = hero.nativeSocial?.copy(bonds = NativeBondSnapshot(emptySet(), emptyMap(), emptySet())))
            }
            suspend fun tick(date: GameDate, batch: Long, roster: List<HeroSnapshot>) {
                ingestion.process(BridgeSendEventsRequest(
                    campaignKey = key, events = listOf(DayTickEvent(date, roster, repairSnapshotId = if (legacy) null else "capture-$batch")), sessionEpoch = 1, batchSequence = batch,
                ))
            }
            val first = if (outcome == null) swornRoster.map { h ->
                h.copy(nativeSocial = h.nativeSocial?.copy(liveFamily = null))
            } else swornRoster
            tick(day1, 1, first)
            tick(day2, 2, if (outcome == null) clean else swornRoster)
            val pair = HeroPair.of(sibA, sibB)
            suspend fun pending() = queue.poll(key, sessionEpoch = 1).commands.filterIsInstance<RevokeRelationCommand>()
            suspend fun oathRows() = db.socialBondDao().findAllByCampaign(key.value)
                .filter { it.bondType == BondType.SWORN_BOND }
            if (legacy) {
                assertTrue(pending().isEmpty())
                assertTrue(oathRows().all { it.status == SocialBondStatus.ACTIVE })
                return@runTest
            }
            if (outcome != null) {
                val command = pending().single()
                assertEquals("capture-1", command.repairSnapshotId)
                suspend fun ack(proof: BondRepairResult?) = queue.ack(BridgeAckCommandsRequest(
                    campaignKey = key, commandIds = listOf(command.commandId), sessionEpoch = 1,
                    appliedGameDay = day2.gameDay, repairResults = listOfNotNull(proof),
                ))
                val result = BondRepairResult(command.commandId, pair, outcome)
                assertEquals(0, ack(null))
                assertEquals(0, ack(result.copy(pair = HeroPair.of(player, sibB))))
                assertEquals(0, ack(result.copy(status = BondRepairStatus.INCOMPLETE)))
                assertEquals(0, ack(result.copy(status = BondRepairStatus.APPLIED, restoredLevelAToB = RelationLevel.FRIEND)))
                assertEquals(1, pending().size)
                assertEquals(1, oathRows().size)
                assertTrue(oathRows().all { it.status == SocialBondStatus.ACTIVE })
                assertEquals(1, ack(result))
                assertEquals(0, ack(result))
            }
            tick(day3, 3, if (outcome == BondRepairStatus.SKIPPED_PROTECTED) swornRoster else clean)
            assertTrue(pending().isEmpty())
            assertEquals(1, oathRows().size)
            if (outcome == BondRepairStatus.SKIPPED_PROTECTED) {
                assertTrue(oathRows().all { it.status == SocialBondStatus.ACTIVE && it.endReason == null })
            } else {
                assertTrue(oathRows().all { it.endReason == SocialBondEndReason.REVOKED_KINSHIP })
                val overview = SocialOverviewService(
                    session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                    socialBondDao = db.socialBondDao(), familyEvidenceDao = db.familyEvidenceDao(),
                )
                val fromA = overview.journal(key.value, 1L, sibA).lookup!!.rows.single()
                val fromB = overview.journal(key.value, 1L, sibB).lookup!!.rows.single()
                assertEquals(io.github.hvtklab.heroai.contract.social.lookup.LookupFactCode.SIBLING, fromA.facts.single().code)
                assertEquals(io.github.hvtklab.heroai.contract.social.lookup.LookupFactCode.SIBLING, fromB.facts.single().code)
                assertEquals(RelationStage.SAME_BLOOD, fromA.score!!.relationStage)
                assertEquals(RelationStage.SAME_BLOOD, fromB.score!!.relationStage)
                if (outcome == BondRepairStatus.APPLIED) {
                    session.syncSession(BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                        campaign = camp, currentDate = day1, playerHero = HeroRef(player, "Player"), sessionEpoch = 2,
                    ))
                    assertTrue(oathRows().all { it.status == SocialBondStatus.ACTIVE && it.endReason == null })
                    val reopened = queue.poll(key, sessionEpoch = 2).commands.filterIsInstance<RevokeRelationCommand>().single()
                    assertEquals("capture-1", reopened.repairSnapshotId)
                    val restarted = CommandQueueService(
                        db.pendingCommandDao(), tx, db.bridgeSessionDao(), db.campaignDao(),
                        socialBonds = db.socialBondDao(), relationships = db.relationshipDao(),
                    )
                    assertEquals(1, restarted.ack(BridgeAckCommandsRequest(
                        campaignKey = key, sessionEpoch = 2, commandIds = listOf(reopened.commandId),
                        appliedGameDay = day1.gameDay,
                        repairResults = listOf(BondRepairResult(reopened.commandId, pair, BondRepairStatus.SUPERSEDED)),
                    )))
                    assertTrue(oathRows().all { it.status == SocialBondStatus.ACTIVE })
                }
            }
            assertTrue(db.memoryDao().findRecentSocial(key.value, 50).none { it.reasonDetailsJson?.contains("DIVORCED") == true })
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
