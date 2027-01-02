package io.github.hvtklab.heroai.server.logging

import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.BridgeAckCommandsRequest
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.hero.HeroStats
import io.github.hvtklab.heroai.contract.event.PlayerDecisionEvent
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.CampaignKey
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ProvinceId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.server.domain.social.PlayerDecisionProcessor
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MonthlyMajorEventsProcessor
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.RivalContestMode
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import io.github.hvtklab.heroai.server.service.BridgeSessionConflict
import io.github.hvtklab.heroai.server.service.CommandQueueService
import io.github.hvtklab.heroai.server.service.EventIngestionResult
import io.github.hvtklab.heroai.server.service.GameEventProcessor
import io.github.hvtklab.heroai.server.service.NativeSocialDiagnostics
import io.github.hvtklab.heroai.server.service.SessionService
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.slf4j.Logger

class DiagnosticLoggingBehaviorTest {
    private data class LogRecord(val level: String, val message: String)

    private fun recordingLogger(debugEnabled: Boolean = true): Pair<Logger, MutableList<LogRecord>> {
        val records = mutableListOf<LogRecord>()
        val logger = Proxy.newProxyInstance(
            Logger::class.java.classLoader,
            arrayOf(Logger::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getName" -> "HVTK-Test"
                "isDebugEnabled" -> debugEnabled
                "isTraceEnabled", "isInfoEnabled", "isWarnEnabled", "isErrorEnabled" -> true
                "trace", "debug", "info", "warn", "error" -> {
                    val msg = args?.firstOrNull { it is String } as? String
                    if (msg != null) records += LogRecord(method.name.uppercase(), msg)
                    Unit
                }
                else -> null
            }
        } as Logger
        return logger to records
    }

    @Test
    fun nativeObservationAndShadowDiagnosticsOnlyRunAtDebug() {
        val player = HeroId("player")
        val officer = HeroSnapshot(
            HeroId("officer"), "Officer", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot()),
        )
        val event = DayTickEvent(GameDate(190, 3, 1), listOf(officer))
        for (debugEnabled in listOf(false, true)) {
            val (logger, records) = recordingLogger(debugEnabled)
            NativeSocialDiagnostics.observe(event, player, logger)
            NativeSocialDiagnostics.compare(event, player, emptyMap(), false, logger)
            if (debugEnabled) {
                assertTrue(records.any { it.level == "DEBUG" && it.message.startsWith("native_social_observations ") })
                assertTrue(records.any { it.level == "DEBUG" && it.message.startsWith("native_social_diagnostics ") })
            } else {
                assertTrue(records.isEmpty())
            }
        }
    }

    @Test
    fun monthlyProcessorLogsSummaryBlockedReasonsMissedRollsAndPromptsWithoutNonCandidateSpam() {
        val (logger, records) = recordingLogger()
        val failingRollRandom = object : Random() {
            override fun nextBits(bitCount: Int): Int = 0
            override fun nextInt(until: Int): Int = until - 1
        }
        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = failingRollRandom,
            maxSwornSiblings = 1,
            nextCommandId = { CommandId("cmd-${++seq}") },
            log = logger,
        )

        val shu = FactionId("shu")
        val date = GameDate(191, 6, 1)
        val monthIndex = date.inWholeMonths

        val player = HeroSnapshot(
            heroId = HeroId("hero_player"), name = "Liu Bei", factionId = shu,
            gender = HeroGender.MALE, age = 30, stats = HeroStats(valor = 90, charm = 92),
            traits = listOf("LikeWine"),
        )
        val proposalNpc = HeroSnapshot(
            heroId = HeroId("hero_proposal"), name = "Zhao Yun", factionId = shu,
            gender = HeroGender.MALE, age = 26, stats = HeroStats(valor = 96),
            traits = listOf("LikeWine"),
            nativePlayerMetrics = RelationMetrics(favor = 1300),
        )
        val cooldownA = HeroSnapshot(HeroId("hero_cd_a"), "Cooldown A", factionId = shu, gender = HeroGender.MALE, age = 25)
        val cooldownB = HeroSnapshot(HeroId("hero_cd_b"), "Cooldown B", factionId = shu, gender = HeroGender.FEMALE, age = 24)
        val lowCompatA = HeroSnapshot(HeroId("hero_lc_a"), "LowCompat A", factionId = shu, gender = HeroGender.MALE, age = 25, traits = listOf("LikeWine"))
        val lowCompatB = HeroSnapshot(HeroId("hero_lc_b"), "LowCompat B", factionId = shu, gender = HeroGender.FEMALE, age = 24, traits = listOf("HateWine"))
        val underageA = HeroSnapshot(HeroId("hero_young_a"), "Young A", factionId = shu, gender = HeroGender.MALE, age = 17)
        val underageB = HeroSnapshot(HeroId("hero_young_b"), "Young B", factionId = shu, gender = HeroGender.FEMALE, age = 19)
        val maxSwornA = HeroSnapshot(
            heroId = HeroId("hero_sworn_a"),
            name = "Sworn A",
            factionId = shu,
            gender = HeroGender.MALE,
            age = 28,
            traits = listOf("LikeWine"),
            nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(HeroId("hero_other")))),
        )
        val maxSwornB = HeroSnapshot(
            heroId = HeroId("hero_sworn_b"),
            name = "Sworn B",
            factionId = shu,
            gender = HeroGender.MALE,
            age = 27,
            traits = listOf("LikeWine"),
        )
        val missA = HeroSnapshot(HeroId("hero_miss_a"), "Miss A", factionId = shu, gender = HeroGender.MALE, age = 25, stats = HeroStats(charm = 50), traits = listOf("LikeWine"))
        val missB = HeroSnapshot(HeroId("hero_miss_b"), "Miss B", factionId = shu, gender = HeroGender.FEMALE, age = 24, stats = HeroStats(charm = 90), traits = listOf("LikeWine"))
        val rivalSuitor = HeroSnapshot(HeroId("hero_suitor"), "Suitor", factionId = shu, gender = HeroGender.MALE, age = 25, stats = HeroStats(valor = 90), traits = listOf("LikeWine"))
        val sharedCrush = HeroSnapshot(
            heroId = HeroId("hero_crush"),
            name = "Diao Chan",
            factionId = shu,
            gender = HeroGender.FEMALE,
            age = 22,
            isCivil = true,
            stats = HeroStats(intelligence = 88, charm = 95),
            traits = listOf("LikeWine"),
            isPlayerCrush = true,
        )
        val rivalSuitor2 = HeroSnapshot(HeroId("hero_suitor2"), "Zhou Yu", factionId = shu, gender = HeroGender.MALE, age = 25, stats = HeroStats(valor = 90), traits = listOf("LikeWine"))
        val sharedCrush2 = HeroSnapshot(
            heroId = HeroId("hero_crush2"),
            name = "Xiao Qiao",
            factionId = shu,
            gender = HeroGender.FEMALE,
            age = 22,
            isCivil = true,
            stats = HeroStats(intelligence = 88, charm = 95),
            traits = listOf("LikeWine"),
            isPlayerCrush = true,
        )

        val noiseHeroes = (1..50).map { HeroSnapshot(HeroId("noise_$it"), "Noise $it", factionId = shu, gender = HeroGender.MALE, age = 25) }
        val heroes = listOf(
            player, proposalNpc, cooldownA, cooldownB, lowCompatA, lowCompatB,
            underageA, underageB, maxSwornA, maxSwornB, missA, missB, rivalSuitor, sharedCrush,
            rivalSuitor2, sharedCrush2,
        ) + noiseHeroes

        val relationships = linkedMapOf<HeroPair, Relationship>()
        // 1225 non-candidate noise pairs (< 600 points) should emit zero INFO logs
        for (i in noiseHeroes.indices) {
            for (j in i + 1 until noiseHeroes.size) {
                val p = HeroPair.of(noiseHeroes[i].heroId, noiseHeroes[j].heroId)
                relationships[p] = Relationship(pair = p, metrics = RelationMetrics(favor = 200))
            }
        }
        relationships[HeroPair.of(player.heroId, proposalNpc.heroId)] = Relationship(
            pair = HeroPair.of(player.heroId, proposalNpc.heroId),
            metrics = RelationMetrics(favor = 1300),
            compatibility = DynamicCompatibility(battle = 9, social = 3),
        )
        relationships[HeroPair.of(cooldownA.heroId, cooldownB.heroId)] = Relationship(
            pair = HeroPair.of(cooldownA.heroId, cooldownB.heroId),
            metrics = RelationMetrics(favor = 1100),
            compatibility = DynamicCompatibility(battle = 8, social = 4),
            cooldownUntilMonthIndex = monthIndex + 2,
        )
        relationships[HeroPair.of(lowCompatA.heroId, lowCompatB.heroId)] = Relationship(
            pair = HeroPair.of(lowCompatA.heroId, lowCompatB.heroId),
            metrics = RelationMetrics(favor = 1100),
            compatibility = DynamicCompatibility(battle = 0, social = 0),
        )
        relationships[HeroPair.of(underageA.heroId, underageB.heroId)] = Relationship(
            pair = HeroPair.of(underageA.heroId, underageB.heroId),
            metrics = RelationMetrics(favor = 1100),
            compatibility = DynamicCompatibility(battle = 8, social = 4),
        )
        relationships[HeroPair.of(maxSwornA.heroId, maxSwornB.heroId)] = Relationship(
            pair = HeroPair.of(maxSwornA.heroId, maxSwornB.heroId),
            metrics = RelationMetrics(favor = 1200),
            compatibility = DynamicCompatibility(battle = 9, social = 3),
        )
        relationships[HeroPair.of(missA.heroId, missB.heroId)] = Relationship(
            pair = HeroPair.of(missA.heroId, missB.heroId),
            metrics = RelationMetrics(favor = 1200),
            compatibility = DynamicCompatibility(battle = 9, social = 4),
        )
        relationships[HeroPair.of(rivalSuitor.heroId, sharedCrush.heroId)] = Relationship(
            pair = HeroPair.of(rivalSuitor.heroId, sharedCrush.heroId),
            metrics = RelationMetrics(favor = 1150),
            compatibility = DynamicCompatibility(battle = 9, social = 4),
        )
        relationships[HeroPair.of(rivalSuitor2.heroId, sharedCrush2.heroId)] = Relationship(
            pair = HeroPair.of(rivalSuitor2.heroId, sharedCrush2.heroId),
            metrics = RelationMetrics(favor = 900),
            compatibility = DynamicCompatibility(social = 4),
        )

        val pendingRival = PendingChoiceContext.LoveRival(
            commandId = CommandId("cmd-existing-rival"),
            suitorId = rivalSuitor.heroId,
            suitorName = rivalSuitor.name,
            crushId = sharedCrush.heroId,
            crushName = sharedCrush.name,
            isMarriage = false,
            pairPoints = 1150,
            totalCompat = 20,
            contestMode = RivalContestMode.DUEL,
            contestModeLabel = "Duel",
            playerContestScore = 100,
            suitorContestScore = 90,
            playerBaseCompat = 10,
            playerCrushFavor = 700,
        )

        processor.process(
            event = DayTickEvent(date, heroes),
            existingRelationships = relationships,
            playerHeroId = player.heroId,
            activePendingChoices = listOf(pendingRival),
        )

        val infoLines = records.filter { it.level == "INFO" }.map { it.message }
        val debugLines = records.filter { it.level == "DEBUG" }.map { it.message }
        assertTrue(infoLines.none { "noise_" in it }, "Non-candidate pairs must not emit INFO logs")
        assertTrue(infoLines.all { '\n' !in it && '\r' !in it })

        assertTrue(debugLines.any { it.startsWith("milestone_blocked ") && "reason=cooldown" in it && "cooldownUntilMonthIndex=${monthIndex + 2}" in it })
        assertTrue(debugLines.any { it.startsWith("milestone_blocked ") && "reason=low_compat" in it && "effPts=1100" in it && "totalCompat=" in it })
        assertTrue(debugLines.any { it.startsWith("milestone_blocked ") && "reason=underage" in it })
        assertTrue(debugLines.any { it.startsWith("milestone_blocked ") && "reason=max_sworn" in it })
        assertTrue(debugLines.any { it.startsWith("milestone_blocked ") && "reason=rival_already_pending" in it })
        assertTrue(debugLines.any {
            it.startsWith("milestone_missed ") &&
                "effPts=1200" in it && "totalCompat=" in it && "chance=" in it && "roll=" in it &&
                "cooldownUntilMonthIndex=${monthIndex + 3}" in it && "involvesPlayer=false" in it
        })
        assertTrue(infoLines.any {
            it.startsWith("proposal_prompt_queued ") && "kind=SWORN" in it && "npcName=\"Zhao Yun\"" in it && "commandId=cmd-" in it
        })
        assertTrue(infoLines.any {
            it.startsWith("rival_prompt_queued ") && "suitorId=hero_suitor2" in it && "crushId=hero_crush2" in it && "commandId=cmd-" in it
        })
        assertTrue(infoLines.any {
            it.startsWith("monthly_milestones_summary ") && "monthIndex=$monthIndex" in it && "cooldownSkipped=1" in it && "promptsQueued=2" in it
        })
    }

    @Test
    fun decisionHandlersLogAcceptDeclineStaleAndRivalOutcomes() {
        val (logger, records) = recordingLogger()
        var seq = 0
        val processor = PlayerDecisionProcessor(
            random = Random(1),
            nextCommandId = { CommandId("cmd-${++seq}") },
            log = logger,
        )
        val player = HeroId("hero_player")
        val npc = HeroId("hero_npc")
        val proposal = PendingChoiceContext.Proposal(
            commandId = CommandId("cmd-prop-1"),
            kind = ProposalKind.CONFESS,
            npcId = npc,
            npcName = "Zhen Ji",
            effectivePoints = 900,
            totalCompat = 22,
        )

        processor.process(proposal, choiceIndex = 0, playerHeroId = player, relationships = emptyMap(), gameDay = 100, monthIndex = 3)
        processor.process(proposal, choiceIndex = 1, playerHeroId = player, relationships = emptyMap(), gameDay = 100, monthIndex = 3)
        processor.process(
            proposal,
            choiceIndex = 0,
            playerHeroId = player,
            relationships = mapOf(HeroPair.of(player, npc) to Relationship(HeroPair.of(player, npc), bond = BondType.LOVER)),
            gameDay = 100,
            monthIndex = 3,
        )

        val rival = PendingChoiceContext.LoveRival(
            commandId = CommandId("cmd-rival-1"),
            suitorId = HeroId("hero_lu"),
            suitorName = "Lu Bu",
            crushId = HeroId("hero_diaochan"),
            crushName = "Diao Chan",
            isMarriage = false,
            pairPoints = 900,
            totalCompat = 22,
            contestMode = RivalContestMode.DUEL,
            contestModeLabel = "Duel",
            playerContestScore = 500,
            suitorContestScore = 400,
            playerBaseCompat = 15,
            playerCrushFavor = 800,
        )
        processor.process(rival, choiceIndex = 2, playerHeroId = player, relationships = emptyMap(), gameDay = 101, monthIndex = 3)
        processor.process(rival, choiceIndex = 1, playerHeroId = player, relationships = emptyMap(), gameDay = 101, monthIndex = 3)
        processor.process(rival, choiceIndex = 0, playerHeroId = player, relationships = emptyMap(), gameDay = 101, monthIndex = 3)

        assertTrue(records.any { it.level == "INFO" && it.message.startsWith("proposal_decision ") && "decision=accept" in it.message && "kind=CONFESS" in it.message })
        assertTrue(records.any { it.level == "INFO" && it.message.startsWith("proposal_decision ") && "decision=decline" in it.message && "kind=CONFESS" in it.message })
        assertTrue(records.any { it.level == "WARN" && it.message.startsWith("proposal_decision_stale ") && "existingType=LOVER" in it.message })
        assertTrue(records.any { it.level == "INFO" && it.message.startsWith("rival_decision ") && "choice=bless" in it.message && "winner=suitor" in it.message })
        assertTrue(records.any { it.level == "INFO" && it.message.startsWith("rival_decision ") && "choice=contest" in it.message && "mode=DUEL" in it.message })
        assertTrue(records.any { it.level == "INFO" && it.message.startsWith("rival_decision ") && "choice=let_decide" in it.message })
    }

    @Test
    fun servicesEmitConciseWarningsWithoutNormalDayTickSpamOrJournalPollution() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-diag-test").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)

        try {
            val (sessionLog, sessionRecords) = recordingLogger()
            val (bridgeLog, bridgeRecords) = recordingLogger()
            val tx = RoomTransactionRunner(db)

            val sessionService = SessionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
                pendingChoiceDao = db.pendingChoiceDao(),
                bridgeSessionDao = db.bridgeSessionDao(),
                log = sessionLog,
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
                pendingChoiceDao = db.pendingChoiceDao(),
                bridgeSessionDao = db.bridgeSessionDao(),
                log = bridgeLog,
            )
            val queueService = CommandQueueService(
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
                bridgeSessionDao = db.bridgeSessionDao(),
                campaignDao = db.campaignDao(),
                log = bridgeLog,
            )

            val campaign = CampaignRef(HeroId("hero_player"), ScenarioId("s190"), "Liu Bei", 161)
            val playerRef = HeroRef(HeroId("hero_player"), "Liu Bei")
            val key = sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = campaign, currentDate = GameDate(190, 1, 1), playerHero = playerRef, sessionEpoch = 1L),
            ).campaignKey

            // Save reload at same day
            sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = campaign, currentDate = GameDate(190, 1, 1), playerHero = playerRef, sessionEpoch = 2L),
            )
            assertTrue(sessionRecords.any { it.level == "INFO" && it.message.startsWith("session_sync ") && "mode=new_campaign" in it.message })
            assertTrue(sessionRecords.any { it.level == "INFO" && it.message.startsWith("session_sync ") && "mode=save_reload" in it.message })

            // Normal DayTick with 20 heroes produces zero bridge INFO/WARN spam and zero diagnostic memories
            bridgeRecords.clear()
            val prov = ProvinceId("prov_1")
            val roster = (1..20).map { HeroSnapshot(HeroId("h_$it"), "Hero $it", provinceId = prov) }
            ingestionService.process(
                BridgeSendEventsRequest(
                    campaignKey = key,
                    events = listOf(DayTickEvent(GameDate(190, 1, 2), roster)),
                    sessionEpoch = 2L,
                    batchSequence = 1L,
                ),
            )
            assertEquals(0, bridgeRecords.count { it.level == "INFO" || it.level == "WARN" })
            assertEquals(0L, db.memoryDao().countActiveByCampaign(key.value))

            // An unversioned request during an epoch session emits a warning.
            val conflict = assertFailsWith<BridgeSessionConflict> { ingestionService.process(
                BridgeSendEventsRequest(
                    campaignKey = CampaignKey("missing_camp"),
                    events = listOf(PlayerDecisionEvent(CommandId("cmd-missing"), 0)),
                ),
            ) }
            assertEquals("session_required", conflict.reason)
            assertTrue(bridgeRecords.any { it.level == "WARN" && it.message.startsWith("event_batch_conflict ") && "reason=session_required" in it.message })

            val cmd = AdjustRelationMetricsCommand(CommandId("cmd-real"), HeroPair.of(HeroId("hero_player"), HeroId("h_1")), RelationMetrics(favor = 5))
            queueService.enqueue(key, gameDay = GameDate(190, 1, 2).gameDay, commands = listOf(cmd))
            val acked = queueService.ack(
                BridgeAckCommandsRequest(
                    campaignKey = key,
                    commandIds = listOf(CommandId("cmd-real"), CommandId("cmd-unavailable")),
                    sessionEpoch = 2L,
                    appliedGameDay = GameDate(190, 1, 2).gameDay,
                ),
            )
            assertEquals(1, acked)
            assertTrue(bridgeRecords.any {
                it.level == "WARN" && it.message.startsWith("command_ack_incomplete ") &&
                    "requested=2" in it.message && "acked=1" in it.message
            })

            ingestionService.process(
                BridgeSendEventsRequest(
                    campaignKey = key,
                    events = listOf(PlayerDecisionEvent(CommandId("cmd-unknown"), 0)),
                    sessionEpoch = 2L,
                    batchSequence = 2L,
                ),
            )
            assertTrue(bridgeRecords.any { it.level == "WARN" && it.message.startsWith("player_decision_ignored ") && "reason=pending_choice_missing" in it.message })

            // Advance then rewind + stale conflict emit WARN
            sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = campaign, currentDate = GameDate(190, 2, 1), playerHero = playerRef, sessionEpoch = 3L),
            )
            sessionService.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = campaign, currentDate = GameDate(190, 1, 5), playerHero = playerRef, sessionEpoch = 4L),
            )
            assertTrue(sessionRecords.any { it.level == "WARN" && it.message.startsWith("session_rewind ") && "incomingDay=" in it.message })

            assertFailsWith<BridgeSessionConflict> {
                sessionService.syncSession(
                    BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = campaign, currentDate = GameDate(190, 1, 5), playerHero = playerRef, sessionEpoch = 3L),
                )
            }
            assertTrue(sessionRecords.any { it.level == "WARN" && it.message.startsWith("session_sync_conflict ") && "reason=stale_session" in it.message })
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
