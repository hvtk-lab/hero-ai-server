package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.event.BattleEndedEvent
import io.github.hvtklab.heroai.contract.event.BattleSide
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class RelationshipRewindTest {
    @Test
    fun rewindRestoresEarlierSnapshotForExistingPairAndHidesPostCutoffPair() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-relationship-rewind-test").toFile()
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
                    random = Random(42),
                    nextCommandId = { CommandId("cmd-${++cmdSeq}") },
                ),
                dailySocialProcessor = DailySocialProcessor(
                    random = Random(42),
                    nextCommandId = { CommandId("cmd-${++cmdSeq}") },
                ),
                monthlyDecayProcessor = MonthlyDecayProcessor(
                    nextCommandId = { CommandId("cmd-${++cmdSeq}") },
                ),
                transactionRunner = tx,
            )

            val campaignRef = CampaignRef(
                playerId = HeroId("hero_liubei"),
                scenarioId = ScenarioId("scenario_190"),
                playerName = "Liu Bei",
                birthYear = 161,
            )
            val liuBei = HeroId("hero_liubei")
            val guanYu = HeroId("hero_guanyu")
            val zhangFei = HeroId("hero_zhangfei")
            val earlyPair = HeroPair.of(liuBei, guanYu)
            val latePair = HeroPair.of(liuBei, zhangFei)

            val day10 = GameDate(190, 1, 10)
            val day30 = GameDate(190, 1, 30)
            val day50 = GameDate(190, 2, 20)

            val sync1 = sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = campaignRef,
                    currentDate = day10,
                    playerHero = HeroRef(liuBei, "Liu Bei"),
                ),
            )

            // Day 10: Liu Bei + Guan Yu fight together (snapshot #1)
            eventService.ingest(
                BridgeSendEventsRequest(
                    campaignKey = sync1.campaignKey,
                    events = listOf(
                        BattleEndedEvent(
                            date = day10,
                            cityId = CityId("city_xiapi"),
                            cityName = "Xiapi",
                            sides = listOf(BattleSide(won = true, participantIds = listOf(liuBei, guanYu))),
                        ),
                    ),
                ),
            )
            val snapDay10 = db.relationshipDao().findActivePair(
                sync1.campaignKey.value,
                earlyPair.heroA.value,
                earlyPair.heroB.value,
            )
            assertNotNull(snapDay10)
            val affinityAtDay10 = snapDay10.totalRelationPoints
            val battleCompatAtDay10 = snapDay10.battleCompat
            assertEquals(BattleBondProcessor.WON_DYNAMIC_COMPAT, battleCompatAtDay10)

            // Day 50: Liu Bei + Guan Yu fight AGAIN (snapshot #2), and Liu Bei + Zhang Fei fight for the first time
            sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = campaignRef,
                    currentDate = day50,
                    playerHero = HeroRef(liuBei, "Liu Bei"),
                ),
            )
            eventService.ingest(
                BridgeSendEventsRequest(
                    campaignKey = sync1.campaignKey,
                    events = listOf(
                        BattleEndedEvent(
                            date = day50,
                            cityId = CityId("city_xuchang"),
                            cityName = "Xuchang",
                            sides = listOf(BattleSide(won = true, participantIds = listOf(liuBei, guanYu))),
                        ),
                        BattleEndedEvent(
                            date = day50,
                            cityId = CityId("city_xuchang"),
                            cityName = "Xuchang",
                            sides = listOf(BattleSide(won = false, participantIds = listOf(liuBei, zhangFei))),
                        ),
                    ),
                ),
            )

            val snapDay50 = db.relationshipDao().findActivePair(
                sync1.campaignKey.value,
                earlyPair.heroA.value,
                earlyPair.heroB.value,
            )
            assertNotNull(snapDay50)
            assertTrue(snapDay50.totalRelationPoints > affinityAtDay10)
            assertEquals(BattleBondProcessor.WON_DYNAMIC_COMPAT * 2, snapDay50.battleCompat)
            assertEquals(2, db.relationshipDao().findActiveByCampaign(sync1.campaignKey.value).size)

            // Rewind to Day 30 -> Day 50 snapshots reverted; Day 10 snapshot for Liu Bei + Guan Yu MUST remain intact!
            val rewind = sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = campaignRef,
                    currentDate = day30,
                    playerHero = HeroRef(liuBei, "Liu Bei"),
                ),
            )
            assertEquals(day50.gameDay, rewind.rewoundFromDay)

            val restoredEarly = db.relationshipDao().findActivePair(
                sync1.campaignKey.value,
                earlyPair.heroA.value,
                earlyPair.heroB.value,
            )
            assertNotNull(restoredEarly)
            assertEquals(day10.gameDay, restoredEarly.gameDay)
            assertEquals(affinityAtDay10, restoredEarly.totalRelationPoints)
            assertEquals(battleCompatAtDay10, restoredEarly.battleCompat)

            // Brand-new pair from Day 50 disappears after rewind
            val revertedLate = db.relationshipDao().findActivePair(
                sync1.campaignKey.value,
                latePair.heroA.value,
                latePair.heroB.value,
            )
            assertNull(revertedLate)

            val activeAfterRewind = db.relationshipDao().findActiveByCampaign(sync1.campaignKey.value)
            assertEquals(1, activeAfterRewind.size)
            assertEquals(affinityAtDay10, activeAfterRewind.single().totalRelationPoints)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
