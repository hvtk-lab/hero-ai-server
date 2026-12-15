package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.bridge.command.PromptPlayerChoiceCommand
import io.github.hvtklab.heroai.contract.bridge.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.bridge.event.BridgeEventBatchRequest
import io.github.hvtklab.heroai.contract.bridge.event.DayTickEvent
import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.bridge.event.HeroStats
import io.github.hvtklab.heroai.contract.bridge.event.PlayerDecisionEvent
import io.github.hvtklab.heroai.contract.bridge.session.SessionSyncRequest
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.HeroGender
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRef
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.server.domain.social.PlayerDecisionProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MonthlyMajorEventsProcessor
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

class MajorEventsAndDecisionFlowTest {
    @Test
    fun seedsHistoricalRunsMonthlyMajorEventsPersistsPendingChoiceAndResolvesDecision() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-major-flow").toFile()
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
            )
            var seq = 0
            val nextCmd = { CommandId("cmd-${++seq}") }
            val eventService = EventIngestionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                battleBondProcessor = BattleBondProcessor(random = Random(1), nextCommandId = nextCmd),
                dailySocialProcessor = DailySocialProcessor(random = Random(1), nextCommandId = nextCmd),
                monthlyDecayProcessor = MonthlyDecayProcessor(nextCommandId = nextCmd),
                transactionRunner = tx,
                monthlyMajorEventsProcessor = MonthlyMajorEventsProcessor(random = Random(1), nextCommandId = nextCmd),
                playerDecisionProcessor = PlayerDecisionProcessor(random = Random(1), nextCommandId = nextCmd),
                pendingChoiceDao = db.pendingChoiceDao(),
                nextCommandId = nextCmd,
            )
            val commandQueueService = CommandQueueService(
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
            )

            val playerId = HeroId("hero_liubei")
            val sync = sessionService.syncSession(
                SessionSyncRequest(
                    campaign = CampaignRef(playerId, ScenarioId("s190"), "Liu Bei", 161),
                    currentDate = GameDate(190, 1, 1),
                    playerHero = HeroRef(playerId, "Liu Bei"),
                ),
            )

            val shu = FactionId("shu")
            val liubei = HeroSnapshot(
                heroId = playerId,
                name = "Liu Bei",
                factionId = shu,
                gender = HeroGender.MALE,
                age = 29,
                stats = HeroStats(leadership = 85, charm = 95),
                traits = listOf("LikeWine", "LikeForce"),
                nativeRelations = mapOf(HeroId("hero_guanyu") to HeroRelationType.SWORN_SIBLING),
            )
            val guanyu = HeroSnapshot(heroId = HeroId("hero_guanyu"), name = "Guan Yu", factionId = shu)
            val zhaoyun = HeroSnapshot(
                heroId = HeroId("hero_zhaoyun"),
                name = "Zhao Yun",
                factionId = shu,
                gender = HeroGender.MALE,
                age = 24,
                stats = HeroStats(valor = 96),
                traits = listOf("LikeWine", "LikeForce"),
                nativePlayerMetrics = RelationMetrics(favor = 1350),
            )

            // Advance to next month so monthly major events run alongside initial historical seeding
            eventService.ingest(
                BridgeEventBatchRequest(
                    campaignKey = sync.campaignKey,
                    events = listOf(DayTickEvent(GameDate(190, 2, 1), listOf(liubei, guanyu, zhaoyun))),
                ),
            )

            val swornSeeded = db.relationshipDao().findActivePair(
                sync.campaignKey.value,
                HeroPair.of(playerId, guanyu.heroId).heroA.value,
                HeroPair.of(playerId, guanyu.heroId).heroB.value,
            )
            assertEquals(HeroRelationType.SWORN_SIBLING, swornSeeded?.relationType)

            val polled = commandQueueService.poll(sync.campaignKey)
            val prompt = polled.commands.filterIsInstance<PromptPlayerChoiceCommand>().single()
            assertEquals(1, db.pendingChoiceDao().findActiveUnresolved(sync.campaignKey.value).size)

            // Out-of-bounds choiceIndex leaves pending choice unresolved
            eventService.ingest(
                BridgeEventBatchRequest(
                    campaignKey = sync.campaignKey,
                    events = listOf(PlayerDecisionEvent(commandId = prompt.commandId, choiceIndex = 99)),
                ),
            )
            assertEquals(1, db.pendingChoiceDao().findActiveUnresolved(sync.campaignKey.value).size)

            // Player accepts Zhao Yun's sworn brotherhood proposal
            eventService.ingest(
                BridgeEventBatchRequest(
                    campaignKey = sync.campaignKey,
                    events = listOf(PlayerDecisionEvent(commandId = prompt.commandId, choiceIndex = 0)),
                ),
            )

            assertTrue(db.pendingChoiceDao().findActiveUnresolved(sync.campaignKey.value).isEmpty())
            val zhaoPair = HeroPair.of(playerId, zhaoyun.heroId)
            val zhaoRel = db.relationshipDao().findActivePair(
                sync.campaignKey.value,
                zhaoPair.heroA.value,
                zhaoPair.heroB.value,
            )
            assertEquals(HeroRelationType.SWORN_SIBLING, zhaoRel?.relationType)

            val afterCommands = commandQueueService.poll(sync.campaignKey).commands
            val setRel = afterCommands.filterIsInstance<SetRelationCommand>().single()
            assertEquals(HeroRelationType.SWORN_SIBLING, setRel.relationType)

            // Rewind before the seeding day: historicalSeeded resets so next tick re-seeds native relations
            sessionService.syncSession(
                SessionSyncRequest(
                    campaign = CampaignRef(playerId, ScenarioId("s190"), "Liu Bei", 161),
                    currentDate = GameDate(190, 1, 10),
                    playerHero = HeroRef(playerId, "Liu Bei"),
                ),
            )
            eventService.ingest(
                BridgeEventBatchRequest(
                    campaignKey = sync.campaignKey,
                    events = listOf(DayTickEvent(GameDate(190, 1, 11), listOf(liubei, guanyu))),
                ),
            )
            val reseeded = db.relationshipDao().findActivePair(
                sync.campaignKey.value,
                HeroPair.of(playerId, guanyu.heroId).heroA.value,
                HeroPair.of(playerId, guanyu.heroId).heroB.value,
            )
            assertEquals(HeroRelationType.SWORN_SIBLING, reseeded?.relationType)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
