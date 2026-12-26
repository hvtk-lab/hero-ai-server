package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.BridgeAckCommandsRequest
import io.github.hvtklab.heroai.contract.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.event.BattleEndedEvent
import io.github.hvtklab.heroai.contract.event.BattleSide
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.session.ServerSyncSessionResponse
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ProvinceId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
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
            val eventService = EventIngestionService(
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
                BridgeSyncSessionRequest(
                    campaign = campaignRef,
                    currentDate = GameDate(190, 5, 1),
                    playerHero = HeroRef(HeroId("hero_caocao"), "Cao Cao"),
                ),
            )

            // 7 consecutive wins with the same pair -> battleCompat capped at +18 (7 * 3 = 21 -> 18)
            repeat(7) { idx ->
                val result = eventService.ingest(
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
                BridgeSyncSessionRequest(
                    campaign = campaignRef,
                    currentDate = GameDate(190, 8, 10),
                    playerHero = HeroRef(HeroId("hero_caocao"), "Cao Cao"),
                ),
            )
            eventService.ingest(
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
                BridgeSyncSessionRequest(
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
            val dayTickAck = eventService.ingest(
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
        eventService.ingest(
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
            BridgeSyncSessionRequest(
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
        val eventService: EventIngestionService,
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
            val eventService = EventIngestionService(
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
                BridgeSyncSessionRequest(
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
            eventService.ingest(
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
}
