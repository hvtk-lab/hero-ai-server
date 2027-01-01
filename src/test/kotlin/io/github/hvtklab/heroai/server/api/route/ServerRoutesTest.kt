package io.github.hvtklab.heroai.server.api.route

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.BridgeAckCommandsRequest
import io.github.hvtklab.heroai.contract.command.ServerCommandBatchResponse
import io.github.hvtklab.heroai.contract.event.BattleEndedEvent
import io.github.hvtklab.heroai.contract.event.BattleSide
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.event.ServerEventAckResponse
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.session.ServerSyncSessionResponse
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ProvinceId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.session.ServerStatusDto
import io.github.hvtklab.heroai.contract.social.crush.BridgeSetCrushRequest
import io.github.hvtklab.heroai.contract.social.crush.PlayerCrushStatusDto
import io.github.hvtklab.heroai.contract.social.crush.PlayerCrushesDto
import io.github.hvtklab.heroai.contract.social.journal.SocialJournalDto
import io.github.hvtklab.heroai.contract.social.overview.SocialOverviewDto
import io.github.hvtklab.heroai.server.api.config.heroAiModule
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettingsStore
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import io.github.hvtklab.heroai.server.service.CommandQueueService
import io.github.hvtklab.heroai.server.service.EventIngestionService
import io.github.hvtklab.heroai.server.service.SessionService
import io.github.hvtklab.heroai.server.service.SocialOverviewService
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ServerRoutesTest {
    @Test
    fun readinessSyncEventCommandAndStatusEndpointsWorkEndToEnd() = testApplication {
        val tempDir = Files.createTempDirectory("hero-ai-routes-test").toFile()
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
            val settings = SocialSettingsStore()
            val eventIngestionService = EventIngestionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                battleBondProcessor = BattleBondProcessor(random = Random(1)),
                dailySocialProcessor = DailySocialProcessor(random = Random(1)),
                socialSettingsStore = settings,
                monthlyDecayProcessor = MonthlyDecayProcessor(),
                transactionRunner = tx,
            )
            val commandQueueService = CommandQueueService(
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
            )
            application {
                heroAiModule(sessionService, eventIngestionService, commandQueueService, socialSettingsStore = settings)
            }

            val ready = client.get("/ready")
            assertEquals(HttpStatusCode.OK, ready.status)
            val identity = ContractJson.decodeFromString<ServerIdentity>(ready.bodyAsText())
            assertEquals("hero-ai-server", identity.application)
            assertEquals("ready", identity.status)
            assertTrue(identity.version.isNotBlank())

            val syncReq = BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                campaign = CampaignRef(HeroId("hero_caocao"), ScenarioId("scenario_190"), "Cao Cao", 155),
                currentDate = GameDate(190, 3, 15),
                playerHero = HeroRef(HeroId("hero_caocao"), "Cao Cao"),
            )
            assertEquals(syncReq.schemaVersion, identity.protocolVersion)
            val incompatible = client.post("/api/v1/session/sync") {
                contentType(ContentType.Application.Json)
                setBody(ContractJson.encodeToString(syncReq.copy(schemaVersion = identity.protocolVersion + 1)))
            }
            assertEquals(HttpStatusCode.Conflict, incompatible.status)
            assertTrue(incompatible.bodyAsText().contains("unsupported_protocol"))

            val syncResponse = client.post("/api/v1/session/sync") {
                contentType(ContentType.Application.Json)
                setBody(ContractJson.encodeToString(syncReq))
            }
            assertEquals(HttpStatusCode.OK, syncResponse.status)
            val syncDto = ContractJson.decodeFromString<ServerSyncSessionResponse>(syncResponse.bodyAsText())
            assertNotNull(syncDto.campaignKey.value)

            val statusResponse = client.get("/api/v1/status")
            assertEquals(HttpStatusCode.OK, statusResponse.status)
            val statusDto = ContractJson.decodeFromString<ServerStatusDto>(statusResponse.bodyAsText())
            assertTrue(statusDto.online)
            assertEquals(syncDto.campaignKey, statusDto.activeCampaignKey)
            assertEquals("Cao Cao", statusDto.activeCampaign?.playerName)
            assertEquals(GameDate(190, 3, 15), statusDto.lastGameDate)

            val eventBatch = BridgeSendEventsRequest(
                campaignKey = syncDto.campaignKey,
                events = listOf(
                    BattleEndedEvent(
                        date = GameDate(190, 3, 15),
                        cityId = CityId("city_luoyang"),
                        cityName = "Luoyang",
                        sides = listOf(BattleSide(won = true, participantIds = listOf(HeroId("hero_caocao"), HeroId("hero_xiahou")))),
                    ),
                ),
            )
            val eventResponse = client.post("/api/v1/events/batch") {
                contentType(ContentType.Application.Json)
                setBody(ContractJson.encodeToString(eventBatch))
            }
            assertEquals(HttpStatusCode.Accepted, eventResponse.status)
            val ackDto = ContractJson.decodeFromString<ServerEventAckResponse>(eventResponse.bodyAsText())
            assertTrue(ackDto.accepted)
            assertEquals(1, ackDto.processedEvents)
            assertEquals(2, ackDto.queuedCommands)

            val cmdResponse = client.get("/api/v1/commands?campaignKey=${syncDto.campaignKey.value}")
            assertEquals(HttpStatusCode.OK, cmdResponse.status)
            val cmdBatch = ContractJson.decodeFromString<ServerCommandBatchResponse>(cmdResponse.bodyAsText())
            assertEquals(2, cmdBatch.commands.size)

            val ackRequest = BridgeAckCommandsRequest(
                campaignKey = syncDto.campaignKey,
                commandIds = cmdBatch.commands.map { it.commandId },
            )
            val ackResponse = client.post("/api/v1/commands/ack") {
                contentType(ContentType.Application.Json)
                setBody(ContractJson.encodeToString(ackRequest))
            }
            assertEquals(HttpStatusCode.OK, ackResponse.status)

            val afterAckResponse = client.get("/api/v1/commands?campaignKey=${syncDto.campaignKey.value}")
            val afterAckBatch = ContractJson.decodeFromString<ServerCommandBatchResponse>(afterAckResponse.bodyAsText())
            assertTrue(afterAckBatch.commands.isEmpty())

            val configured = SocialSettings(socialIntervalDays = 3)
            val updated = client.put("/api/v1/social/settings") {
                contentType(ContentType.Application.Json)
                setBody(ContractJson.encodeToString(configured))
            }
            assertEquals(HttpStatusCode.OK, updated.status)
            assertEquals(configured, ContractJson.decodeFromString<SocialSettings>(updated.bodyAsText()))
            val province = ProvinceId("yan")
            val heroes = listOf(
                HeroSnapshot(HeroId("hero_caocao"), "Cao Cao", provinceId = province),
                HeroSnapshot(HeroId("hero_xiahou"), "Xiahou Dun", provinceId = province),
            )
            val jump = eventBatch.copy(events = listOf(DayTickEvent(GameDate(190, 3, 21), heroes)))
            val tick = client.post("/api/v1/events/batch") {
                contentType(ContentType.Application.Json)
                setBody(ContractJson.encodeToString(jump))
            }
            assertEquals(HttpStatusCode.Accepted, tick.status)
            val journal = db.memoryDao().findActiveByCampaign(syncDto.campaignKey.value)
            assertEquals(listOf(18, 21).map { GameDate(190, 3, it).gameDay },
                journal.map { it.gameDay }.filter { it > syncReq.currentDate.gameDay }.sorted())
            val commands = client.get("/api/v1/commands?campaignKey=${syncDto.campaignKey.value}")
            assertTrue(ContractJson.decodeFromString<ServerCommandBatchResponse>(commands.bodyAsText()).commands.isNotEmpty())
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun socialCrushesAndLookupEndpointsSupportMarkingAndUnmarkingCrushes() = testApplication {
        val tempDir = Files.createTempDirectory("hero-ai-crushes-route-test").toFile()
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
            val eventIngestionService = EventIngestionService(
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
            )
            val commandQueueService = CommandQueueService(
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                campaignDao = db.campaignDao(),
            )
            val socialOverviewService = SocialOverviewService(
                sessionService = sessionService,
                bridgeSessionDao = db.bridgeSessionDao(),
                relationshipDao = db.relationshipDao(),
                memoryDao = db.memoryDao(),
                transactionRunner = tx,
                playerCrushDao = db.playerCrushDao(),
                socialBondDao = db.socialBondDao(),
            )
            application {
                heroAiModule(
                    sessionService, eventIngestionService, commandQueueService,
                    socialOverviewService = socialOverviewService,
                )
            }

            val syncReq = BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                campaign = CampaignRef(HeroId("hero_caocao"), ScenarioId("scenario_190"), "Cao Cao", 155),
                currentDate = GameDate(190, 3, 15),
                playerHero = HeroRef(HeroId("hero_caocao"), "Cao Cao"),
                sessionEpoch = 1L,
            )
            val syncDto = ContractJson.decodeFromString<ServerSyncSessionResponse>(
                client.post("/api/v1/session/sync") {
                    contentType(ContentType.Application.Json)
                    setBody(ContractJson.encodeToString(syncReq))
                }.bodyAsText(),
            )

            val missingQuery = client.get("/api/v1/social/crushes")
            assertEquals(HttpStatusCode.BadRequest, missingQuery.status)

            val crushesEmpty = client.get("/api/v1/social/crushes?campaignKey=${syncDto.campaignKey.value}&sessionEpoch=1")
            assertEquals(HttpStatusCode.OK, crushesEmpty.status)
            assertEquals(emptyList(), ContractJson.decodeFromString<PlayerCrushesDto>(crushesEmpty.bodyAsText()).crushHeroIds)

            val selfCrush = client.put("/api/v1/social/crushes?campaignKey=${syncDto.campaignKey.value}&sessionEpoch=1") {
                contentType(ContentType.Application.Json)
                setBody(ContractJson.encodeToString(BridgeSetCrushRequest(HeroId("hero_caocao"), true)))
            }
            assertEquals(HttpStatusCode.BadRequest, selfCrush.status)

            val markCrush = client.put("/api/v1/social/crushes?campaignKey=${syncDto.campaignKey.value}&sessionEpoch=1") {
                contentType(ContentType.Application.Json)
                setBody(ContractJson.encodeToString(BridgeSetCrushRequest(HeroId("hero_diaochan"), true)))
            }
            assertEquals(HttpStatusCode.OK, markCrush.status)
            val marked = ContractJson.decodeFromString<PlayerCrushStatusDto>(markCrush.bodyAsText())
            assertTrue(marked.isCrush)
            assertEquals(listOf(HeroId("hero_diaochan")), marked.crushHeroIds)

            val lookupMarked = client.get(
                "/api/v1/social/journal?campaignKey=${syncDto.campaignKey.value}&sessionEpoch=1&heroId=hero_diaochan",
            )
            assertEquals(HttpStatusCode.OK, lookupMarked.status)
            assertTrue(ContractJson.decodeFromString<SocialJournalDto>(lookupMarked.bodyAsText()).isCrush)

            val unmarkCrush = client.put("/api/v1/social/crushes?campaignKey=${syncDto.campaignKey.value}&sessionEpoch=1") {
                contentType(ContentType.Application.Json)
                setBody(ContractJson.encodeToString(BridgeSetCrushRequest(HeroId("hero_diaochan"), false)))
            }
            assertEquals(HttpStatusCode.OK, unmarkCrush.status)
            val unmarked = ContractJson.decodeFromString<PlayerCrushStatusDto>(unmarkCrush.bodyAsText())
            assertFalse(unmarked.isCrush)
            assertEquals(emptyList(), unmarked.crushHeroIds)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun socialJournalRouteReturnsNpcAndPlayerRelationshipsOrderedAndWithoutStrangers() = testApplication {
        val tempDir = Files.createTempDirectory("hero-ai-journal-npc-route-test").toFile()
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
            val eventIngestionService = EventIngestionService(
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
            )
            val commandQueueService = CommandQueueService(
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                campaignDao = db.campaignDao(),
            )
            val socialOverviewService = SocialOverviewService(
                sessionService = sessionService,
                bridgeSessionDao = db.bridgeSessionDao(),
                relationshipDao = db.relationshipDao(),
                memoryDao = db.memoryDao(),
                transactionRunner = tx,
                playerCrushDao = db.playerCrushDao(),
                socialBondDao = db.socialBondDao(),
            )
            application {
                heroAiModule(
                    sessionService, eventIngestionService, commandQueueService,
                    socialOverviewService = socialOverviewService,
                )
            }

            val syncReq = BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                campaign = CampaignRef(HeroId("hero_caocao"), ScenarioId("scenario_190"), "Cao Cao", 155),
                currentDate = GameDate(190, 3, 15),
                playerHero = HeroRef(HeroId("hero_caocao"), "Cao Cao"),
                sessionEpoch = 1L,
            )
            val syncDto = ContractJson.decodeFromString<ServerSyncSessionResponse>(
                client.post("/api/v1/session/sync") {
                    contentType(ContentType.Application.Json)
                    setBody(ContractJson.encodeToString(syncReq))
                }.bodyAsText(),
            )

            db.relationshipDao().upsertAll(
                listOf(
                    RelationshipEntity(
                        campaignKey = syncDto.campaignKey.value,
                        heroAId = "hero_caocao",
                        heroBId = "hero_diaochan",
                        gameDay = 10,
                        favor = 120,
                        favorBToA = 120,
                    ),
                    RelationshipEntity(
                        campaignKey = syncDto.campaignKey.value,
                        heroAId = "hero_diaochan",
                        heroBId = "hero_lubu",
                        gameDay = 10,
                        favor = 800,
                        favorBToA = 800,
                        stageAToB = RelationStage.COUPLE,
                        stageBToA = RelationStage.COUPLE,
                    ),
                    RelationshipEntity(
                        campaignKey = syncDto.campaignKey.value,
                        heroAId = "hero_diaochan",
                        heroBId = "hero_guanyu",
                        gameDay = 10,
                        favor = 350,
                        favorBToA = 350,
                        stageAToB = RelationStage.FRIEND,
                        stageBToA = RelationStage.FRIEND,
                    ),
                    RelationshipEntity(
                        campaignKey = syncDto.campaignKey.value,
                        heroAId = "hero_diaochan",
                        heroBId = "hero_zhangfei",
                        gameDay = 10,
                        favor = 10,
                        favorBToA = 10,
                    ),
                ),
            )

            val response = client.get(
                "/api/v1/social/journal?campaignKey=${syncDto.campaignKey.value}&sessionEpoch=1&heroId=hero_diaochan",
            )
            assertEquals(HttpStatusCode.OK, response.status)
            val journal = ContractJson.decodeFromString<SocialJournalDto>(response.bodyAsText())
            assertEquals(
                listOf("hero_lubu", "hero_guanyu", "hero_caocao"),
                journal.lookup!!.rows.map { it.partner.heroId.value },
            )
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mixedPeersRejectBeforeJournalAndMatchedJournalRoundTrips() = testApplication {
        val tempDir = Files.createTempDirectory("hero-ai-f3-protocol").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val sessionService = SessionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val eventIngestionService = EventIngestionService(
                db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                BattleBondProcessor(random = Random(1)), DailySocialProcessor(random = Random(1)), MonthlyDecayProcessor(), tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val commandQueueService = CommandQueueService(db.pendingCommandDao(), tx, db.bridgeSessionDao())
            val socialOverviewService = SocialOverviewService(
                sessionService, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx,
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            application {
                heroAiModule(sessionService, eventIngestionService, commandQueueService, socialOverviewService)
            }

            // Omitting schemaVersion in raw JSON decodes as legacy 1 and MUST be rejected without creating a session.
            val omittedVersionJson = """
                {
                  "campaign": {"playerId":"hero_caocao","scenarioId":"scenario_190","playerName":"Cao Cao","birthYear":155},
                  "currentDate": {"year":190,"month":3,"day":15},
                  "playerHero": {"heroId":"hero_caocao","name":"Cao Cao"},
                  "sessionEpoch": 1
                }
            """.trimIndent()
            val omittedResp = client.post("/api/v1/session/sync") {
                contentType(ContentType.Application.Json)
                setBody(omittedVersionJson)
            }
            assertEquals(HttpStatusCode.Conflict, omittedResp.status)
            assertTrue(omittedResp.bodyAsText().contains("unsupported_protocol"))
            assertEquals(null, db.bridgeSessionDao().active())

            // Explicit legacy schemaVersion = 1 and protocol v2 are rejected without creating a session (I01).
            val legacyReq = BridgeSyncSessionRequest(
                schemaVersion = 1,
                campaign = CampaignRef(HeroId("hero_caocao"), ScenarioId("scenario_190"), "Cao Cao", 155),
                currentDate = GameDate(190, 3, 15),
                playerHero = HeroRef(HeroId("hero_caocao"), "Cao Cao"),
                sessionEpoch = 1L,
            )
            val legacyResp = client.post("/api/v1/session/sync") {
                contentType(ContentType.Application.Json)
                setBody(ContractJson.encodeToString(legacyReq))
            }
            assertEquals(HttpStatusCode.Conflict, legacyResp.status)
            assertTrue(legacyResp.bodyAsText().contains("unsupported_protocol"))
            assertEquals(null, db.bridgeSessionDao().active())

            val v2Resp = client.post("/api/v1/session/sync") {
                contentType(ContentType.Application.Json)
                setBody(ContractJson.encodeToString(legacyReq.copy(schemaVersion = 2)))
            }
            assertEquals(HttpStatusCode.Conflict, v2Resp.status)
            assertTrue(v2Resp.bodyAsText().contains("unsupported_protocol"))
            assertEquals(null, db.bridgeSessionDao().active())

            // Matched protocol version succeeds and serves hero-scoped Lookup + global journal + overview.
            val matchedResp = client.post("/api/v1/session/sync") {
                contentType(ContentType.Application.Json)
                setBody(ContractJson.encodeToString(legacyReq.copy(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION)))
            }
            assertEquals(HttpStatusCode.OK, matchedResp.status)
            val syncDto = ContractJson.decodeFromString<ServerSyncSessionResponse>(matchedResp.bodyAsText())

            // Hero with no relations still returns non-null lookup with empty rows.
            val emptyHeroResp = client.get(
                "/api/v1/social/journal?campaignKey=${syncDto.campaignKey.value}&sessionEpoch=1&heroId=hero_caocao",
            )
            assertEquals(HttpStatusCode.OK, emptyHeroResp.status)
            val emptyHeroJournal = ContractJson.decodeFromString<SocialJournalDto>(emptyHeroResp.bodyAsText())
            assertNotNull(emptyHeroJournal.lookup)
            assertTrue(emptyHeroJournal.lookup!!.rows.isEmpty())

            // Global journal allows lookup == null.
            val globalResp = client.get(
                "/api/v1/social/journal?campaignKey=${syncDto.campaignKey.value}&sessionEpoch=1",
            )
            assertEquals(HttpStatusCode.OK, globalResp.status)
            val globalJournal = ContractJson.decodeFromString<SocialJournalDto>(globalResp.bodyAsText())
            assertEquals(null, globalJournal.lookup)

            // POST participantIds journal works cleanly.
            val postResp = client.post(
                "/api/v1/social/journal?campaignKey=${syncDto.campaignKey.value}&sessionEpoch=1",
            ) {
                contentType(ContentType.Application.Json)
                setBody(ContractJson.encodeToString(listOf("hero_caocao")))
            }
            assertEquals(HttpStatusCode.OK, postResp.status)
            val postJournal = ContractJson.decodeFromString<SocialJournalDto>(postResp.bodyAsText())
            assertEquals(null, postJournal.lookup)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun socialJournalFixtureMatchesContractAndF5Semantics() {
        val resourceStream = requireNotNull(this::class.java.classLoader.getResourceAsStream("social-journal-dto.json")) {
            "Missing server test copy of social-journal-dto.json"
        }
        val serverText = resourceStream.bufferedReader().readText().replace("\r\n", "\n")
        val siblingContractFixture = File("../hero-ai-contract/fixtures/v1/social-journal-dto.json")
        if (siblingContractFixture.isFile) {
            val contractText = siblingContractFixture.readText().replace("\r\n", "\n")
            assertEquals(contractText, serverText, "Server copy of social-journal-dto.json drifted from hero-ai-contract")
        }

        val journal = ContractJson.decodeFromString<SocialJournalDto>(serverText)
        val lookup = requireNotNull(journal.lookup)
        val kinSworn = lookup.rows.single { it.partner.heroId == HeroId("hero_kin_sworn") }
        val scenarioClan = kinSworn.facts.single {
            it.code == io.github.hvtklab.heroai.contract.social.lookup.LookupFactCode.CLANMATE &&
                it.status == io.github.hvtklab.heroai.contract.social.lookup.LookupFactStatus.AT_SCENARIO_START
        }
        assertEquals(io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource.SCENARIO, scenarioClan.source)
        assertEquals(
            setOf(
                io.github.hvtklab.heroai.contract.social.lookup.LookupFilter.BONDS,
                io.github.hvtklab.heroai.contract.social.lookup.LookupFilter.FAMILY,
            ),
            kinSworn.filters,
        )
    }
}
