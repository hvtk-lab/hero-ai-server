package io.github.hvtklab.heroai.server.service

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.BridgeAckCommandsRequest
import io.github.hvtklab.heroai.contract.command.PromptPlayerChoiceCommand
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.event.BattleEndedEvent
import io.github.hvtklab.heroai.contract.event.BattleSide
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.event.PlayerDecisionEvent
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.social.journal.ReasonCode
import io.github.hvtklab.heroai.contract.social.journal.SocialReasonDto
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SiblingRole
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemorySource
import io.github.hvtklab.heroai.server.domain.memory.ParticipantRole
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CuratedGenealogyCatalogue
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CuratedParentLink
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.GenealogyNode
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.ProposalEligibility
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.ProposalFamilyDecision
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.VanillaCampaignVerifier
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.ParentalRole
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.RivalContestMode
import io.github.hvtklab.heroai.server.infra.database.HeroAiDatabase
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryParticipantEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PendingChoiceEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PendingCommandEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PlayerCrushEntity
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class BridgeTimelineTest {
    private val hero = HeroId("player")
    private val partner = HeroId("partner")
    private val start = GameDate(190, 3, 15)
    private val later = start.copy(day = 19)

    @Test
    fun observedNativeSpecialSpouseIsRecordedWithoutQueuingACommandOnRetry() = runTest {
        val directory = Files.createTempDirectory("audit-only").toFile()
        try {
            withDatabase(directory.resolve("memory.db").absolutePath) { db ->
                val services = Services(db)
                val key = services.session.syncSession(sync(1, start)).campaignKey
                val roster = listOf(
                    HeroSnapshot(hero, "Player"),
                    HeroSnapshot(
                        partner, "Partner",
                        nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(spouse = setOf(hero))),
                    ),
                )
                val batch = BridgeSendEventsRequest(
                    campaignKey = key, events = listOf(DayTickEvent(start, roster)),
                    sessionEpoch = 1, batchSequence = 1,
                )
                repeat(2) {
                    assertEquals(EventIngestionResult.Accepted(1, 0), services.ingestion.process(batch))
                }
                assertEquals(BondType.SPOUSE, db.socialBondDao().findActiveByCampaign(key.value).single().bondType)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun nativePlayerCountersReplaceSeedAndSurviveReloadAndRewind() = runTest {
        val directory = Files.createTempDirectory("native-bonds").toFile()
        val path = directory.resolve("memory.db").absolutePath
        try {
            suspend fun snapshot(epoch: Long, date: GameDate, metrics: RelationMetrics, expected: RelationMetrics = metrics) {
                withDatabase(path) { db ->
                    val services = Services(db)
                    val key = services.session.syncSession(sync(epoch, date)).campaignKey
                    val sworn = BondType.SWORN_BOND
                    val roster = listOf(
                        HeroSnapshot(hero, "Player", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(partner)))),
                        HeroSnapshot(partner, "Partner", nativePlayerMetrics = metrics, nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = setOf(hero)))),
                    )
                    services.ingestion.process(
                        BridgeSendEventsRequest(
                            campaignKey = key,
                            events = listOf(DayTickEvent(date, roster)),
                            sessionEpoch = epoch,
                            batchSequence = 1,
                        ),
                    )
                    val row = db.relationshipDao().findActiveByCampaign(key.value).single()
                    assertEquals(BondType.SWORN_BOND, db.socialBondDao().findActiveByCampaign(key.value).single().bondType)
                    assertEquals(expected, RelationMetrics(row.favor, row.respect, row.gratitude, row.approval))
                }
            }

            snapshot(1, start, RelationMetrics(902, 97, 101, 100))
            snapshot(2, start, RelationMetrics(901, 98, 101, 100))
            snapshot(3, later, RelationMetrics(950, 99, 101, 100))
            snapshot(4, start, RelationMetrics(400, 12, 5, 0))
            val pending = AdjustRelationMetricsCommand(
                CommandId("pending"), HeroPair.of(hero, partner), RelationMetrics(favor = 10),
            )
            val campaign = withDatabase(path) { db ->
                val key = db.bridgeSessionDao().active()!!.campaignKey
                val command = PendingCommandEntity(
                    commandId = "pending",
                    campaignKey = key,
                    gameDay = start.gameDay,
                    payloadJson = ContractJson.encodeToString<ServerCommand>(pending),
                )
                db.pendingCommandDao().insertAll(listOf(command))
                key
            }
            snapshot(5, start, RelationMetrics(390, 12, 5, 0), expected = RelationMetrics(400, 12, 5, 0))
            withDatabase(path) { db -> db.pendingCommandDao().markAcked(campaign, listOf("pending")) }
            snapshot(6, start, RelationMetrics())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun durableReceiptsFenceOldTimelinesAndKeepOverviewCampaignScoped() = runTest {
        val directory = Files.createTempDirectory("bridge-timeline").toFile()
        val path = directory.resolve("memory.db").absolutePath
        try {
            val request = sync(epoch = 100, date = start)
            val (key, batch) = withDatabase(path) { db ->
                val services = Services(db)
                val key = services.session.syncSession(request).campaignKey
                val batch = BridgeSendEventsRequest(
                    campaignKey = key,
                    events = listOf(
                        DayTickEvent(later, listOf(HeroSnapshot(hero, "Player"), HeroSnapshot(partner, "Partner"))),
                        BattleEndedEvent(later, cityName = "Xiapi", sides = listOf(BattleSide(won = true, participantIds = listOf(hero, partner)))),
                    ),
                    sessionEpoch = 100,
                    batchSequence = 1,
                )
                val receipt = services.ingestion.process(batch)
                assertEquals(receipt, services.ingestion.process(batch))
                assertEquals(1, db.memoryDao().findActiveByCampaign(key.value).size)
                key to batch
            }

            withDatabase(path) { db ->
                val services = Services(db)
                assertEquals(key, services.session.syncSession(request).campaignKey)
                assertEquals(later, services.session.getServerStatus().lastGameDate)
                val receipt = services.ingestion.process(batch) as EventIngestionResult.Accepted
                assertEquals(2, receipt.processedEvents)
                val overview = services.overview.overview()
                assertEquals("Partner", overview.relationships.single().heroA.name)
                val battle = overview.recentEvents.single()
                assertEquals(later, battle.date)
                assertEquals(ReasonCode("BATTLE_COMRADE"), battle.primaryReason?.code)
                assertEquals(
                    listOf(
                        SocialReasonDto(
                            ReasonCode("VICTORS"),
                            mapOf("value" to "Player, Partner", "ids" to "${hero.value},${partner.value}"),
                        ),
                    ),
                    battle.reasonDetails,
                )
                val localizedBattle = assertNotNull(battle.localizedDescription)
                assertEquals("journal.battle_won", localizedBattle.templateKey)
                assertEquals(battle.description, localizedBattle.fallbackText)
                val journal = services.overview.journal(key.value, 100, partner)
                assertEquals(null, overview.relationships.single().bond)
                assertTrue(journal.lookup!!.rows.isEmpty())
                assertEquals(overview.recentEvents, journal.recentEvents)
                val unrelated = services.overview.journal(key.value, 100, HeroId("unrelated"))
                assertTrue(unrelated.lookup!!.rows.isEmpty())
                assertTrue(unrelated.recentEvents.isEmpty())

                val outsideCircle = MemoryEntity(
                    campaignKey = key.value,
                    gameDay = later.gameDay,
                    source = MemorySource.MOD_SIMULATION,
                    category = MemoryCategory.SOCIAL,
                    content = "Outside the player circle",
                )
                val memoryDao = db.memoryDao()
                RoomTransactionRunner(db).inTransaction {
                    val ids = memoryDao.insertAll(List(50) { outsideCircle })
                    memoryDao.insertParticipants(ids.map { MemoryParticipantEntity(it, "unrelated", ParticipantRole.PRIMARY) })
                }
                val unfiltered = services.overview.journal(key.value, 100, null).recentEvents
                assertEquals(50, unfiltered.size)
                assertEquals("Outside the player circle", unfiltered.first().description)
                assertNull(unfiltered.first().localizedDescription)
                val circle = services.overview.journal(key.value, 100, null, listOf(hero.value, partner.value))
                assertEquals(journal.recentEvents, circle.recentEvents)

                services.session.syncSession(sync(epoch = 101, date = start, scenario = "other"))
                assertEquals("stale_session", assertFailsWith<BridgeSessionConflict> { services.ingestion.process(batch) }.reason)
                assertFailsWith<BridgeSessionConflict> { services.queue.poll(key, 100) }
                assertFailsWith<BridgeSessionConflict> { services.session.syncSession(request) }
                assertFailsWith<BridgeSessionConflict> { services.overview.journal(key.value, 100, partner) }
                assertTrue(services.overview.overview().recentEvents.isEmpty())

                services.session.syncSession(sync(epoch = 102, date = start))
                assertTrue(services.overview.overview().relationships.isEmpty())
                assertTrue(services.overview.overview().recentEvents.isEmpty())
                val rewoundJournal = services.overview.journal(key.value, 102, partner)
                assertTrue(rewoundJournal.lookup!!.rows.isEmpty())
                assertTrue(rewoundJournal.recentEvents.isEmpty())
                assertTrue(services.overview.journal(key.value, 102, null, listOf(hero.value, partner.value)).recentEvents.isEmpty())
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun rewindReopensOnlyTheCommandsThatBelongToTheLoadedTimeline() = runTest {
        val directory = Files.createTempDirectory("bridge-choice").toFile()
        try {
            withDatabase(directory.resolve("memory.db").absolutePath) { db ->
                val services = Services(db)
                val key = services.session.syncSession(sync(1, start)).campaignKey
                val id = CommandId("prompt")
                val text = LocalizedText("choice")
                val prompt = PromptPlayerChoiceCommand(id, text, text, listOf(text, text))
                services.queue.enqueue(key, start.gameDay, listOf(prompt))
                val context: PendingChoiceContext = PendingChoiceContext.Proposal(
                    commandId = id, npcId = partner, npcName = "Partner", kind = ProposalKind.SWORN,
                    effectivePoints = 1_100, totalCompat = 10,
                )
                db.pendingChoiceDao().upsertAll(listOf(PendingChoiceEntity(
                    campaignKey = key.value, commandId = id.value, gameDay = start.gameDay,
                    payloadJson = ContractJson.encodeToString(context),
                )))
                val decision = BridgeSendEventsRequest(
                    campaignKey = key, events = listOf(PlayerDecisionEvent(id, 0, later)), sessionEpoch = 1, batchSequence = 1,
                )
                services.ingestion.process(decision)
                assertEquals(later, services.session.getServerStatus().lastGameDate)
                assertTrue(services.queue.poll(key, 1).commands.none { it.commandId == id })
                assertEquals(0, services.queue.ack(BridgeAckCommandsRequest(
                    campaignKey = key, commandIds = listOf(id), sessionEpoch = 1, appliedGameDay = later.gameDay,
                )))

                val accepted = services.queue.poll(key, 1).commands.filterIsInstance<SetRelationCommand>().single()
                val completed = later.copy(day = later.day + 1)
                val ack = BridgeAckCommandsRequest(
                    campaignKey = key, commandIds = listOf(accepted.commandId),
                    sessionEpoch = 1, appliedGameDay = completed.gameDay,
                )
                assertEquals(1, services.queue.ack(ack))
                assertFalse(services.queue.poll(key, 1).commands.any { it.commandId == accepted.commandId })

                assertEquals(completed.gameDay, services.session.syncSession(sync(2, later)).rewoundFromDay)
                assertTrue(services.queue.poll(key, 2).commands.contains(accepted))
                assertFalse(services.queue.poll(key, 2).commands.any { it.commandId == id })
                assertFailsWith<BridgeSessionConflict> { services.queue.ack(ack) }

                assertEquals(later.gameDay, services.session.syncSession(sync(3, start)).rewoundFromDay)
                assertEquals(prompt, services.queue.poll(key, 3).commands.single())
                assertNotNull(db.pendingChoiceDao().findUnresolvedByCommandId(key.value, id.value))
                assertTrue(services.overview.overview().recentEvents.isEmpty())
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun versionThreeJournalKeepsOriginalRewindDates() = runTest {
        val directory = Files.createTempDirectory("journal-migration").toFile()
        val path = directory.resolve("memory.db").absolutePath
        try {
            val key = withDatabase(path) { db ->
                val key = Services(db).session.syncSession(sync(1, start)).campaignKey.value
                for (day in start.gameDay..start.gameDay + 1) {
                    db.memoryDao().insert(
                        MemoryEntity(
                            campaignKey = key,
                            gameDay = day,
                            source = MemorySource.MOD_SIMULATION,
                            category = MemoryCategory.SOCIAL,
                            content = "Existing journal entry",
                        ),
                    )
                }
                key
            }
            BundledSQLiteDriver().open(path).use { connection ->
                connection.execSQL("DROP TABLE player_crushes")
                connection.execSQL("ALTER TABLE memories DROP COLUMN primary_reason_code")
                connection.execSQL("ALTER TABLE memories DROP COLUMN reason_details_json")
                connection.execSQL("ALTER TABLE memories DROP COLUMN recorded_game_day")
                io.github.hvtklab.heroai.server.infra.database.downgradeV13TablesToVersion(connection, targetVersion = 3)
                connection.execSQL("PRAGMA user_version = 3")
            }
            withDatabase(path) { db ->
                assertEquals(2, db.memoryDao().findActiveByCampaign(key).size)
                db.memoryDao().markRevertedAfter(key, start.gameDay)
                assertEquals(start.gameDay, db.memoryDao().findActiveByCampaign(key).single().gameDay)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun migrationPreservesCampaignsFromThePreviousSchema() = runTest {
        val directory = Files.createTempDirectory("bridge-migration").toFile()
        val path = directory.resolve("memory.db").absolutePath
        try {
            val key = withDatabase(path) { db -> Services(db).session.syncSession(sync(1, start)).campaignKey }
            BundledSQLiteDriver().open(path).use { connection ->
                connection.execSQL("DROP TABLE player_crushes")
                connection.execSQL("DROP TABLE bridge_session")
                connection.execSQL("ALTER TABLE pending_commands DROP COLUMN applied_game_day")
                connection.execSQL("ALTER TABLE pending_choices DROP COLUMN resolved_game_day")
                connection.execSQL("ALTER TABLE memories DROP COLUMN primary_reason_code")
                connection.execSQL("ALTER TABLE memories DROP COLUMN reason_details_json")
                connection.execSQL("ALTER TABLE memories DROP COLUMN recorded_game_day")
                connection.execSQL("ALTER TABLE memories DROP COLUMN localized_description_json")
                io.github.hvtklab.heroai.server.infra.database.downgradeV13TablesToVersion(connection, targetVersion = 1)
                connection.execSQL("PRAGMA user_version = 1")
            }
            withDatabase(path) { db ->
                assertNotNull(db.campaignDao().findByKey(key.value))
                assertEquals(key, Services(db).session.syncSession(sync(2, start)).campaignKey)
                assertEquals(2L, db.bridgeSessionDao().active()?.epoch)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun versionFourPendingRelationSurvivesUpgradeAndAcknowledgement() = runTest {
        val directory = Files.createTempDirectory("legacy-command").toFile()
        val path = directory.resolve("memory.db").absolutePath
        try {
            val key = withDatabase(path) { db ->
                val key = Services(db).session.syncSession(sync(1, start)).campaignKey
                db.pendingCommandDao().insertAll(listOf(PendingCommandEntity(
                    commandId = "legacy", campaignKey = key.value, gameDay = start.gameDay,
                    payloadJson = """{"type":"set_relation","commandId":"legacy",
                        "pair":{"heroA":"partner","heroB":"player"},"relationType":"SWORN_SIBLING"}""",
                )))
                key
            }
            BundledSQLiteDriver().open(path).use { connection ->
                connection.execSQL("DROP TABLE player_crushes")
                connection.execSQL("ALTER TABLE memories DROP COLUMN primary_reason_code")
                connection.execSQL("ALTER TABLE memories DROP COLUMN reason_details_json")
                io.github.hvtklab.heroai.server.infra.database.downgradeV13TablesToVersion(connection, targetVersion = 4)
                connection.execSQL("PRAGMA user_version = 4")
            }
            withDatabase(path) { db ->
                val command = Services(db).queue.poll(key, sessionEpoch = 1L).commands.single()
                assertEquals(CommandId("legacy"), command.commandId)
                assertEquals(BondType.SWORN_BOND, (command as io.github.hvtklab.heroai.contract.command.SetRelationCommand).relation)
                db.pendingCommandDao().markAcked(key.value, listOf("legacy"))
            }
            withDatabase(path) { db -> assertTrue(Services(db).queue.poll(key, sessionEpoch = 1L).commands.isEmpty()) }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun versionFourMigratesToPlayerCrushesAndMarkedCrushTriggersRivalRejectFlow() = runTest {
        val directory = Files.createTempDirectory("crush-migration").toFile()
        val path = directory.resolve("memory.db").absolutePath
        try {
            val key = withDatabase(path) { db -> Services(db).session.syncSession(sync(1, start)).campaignKey }
            BundledSQLiteDriver().open(path).use { connection ->
                connection.execSQL("DROP TABLE player_crushes")
                connection.execSQL("ALTER TABLE memories DROP COLUMN primary_reason_code")
                connection.execSQL("ALTER TABLE memories DROP COLUMN reason_details_json")
                io.github.hvtklab.heroai.server.infra.database.downgradeV13TablesToVersion(connection, targetVersion = 4)
                connection.execSQL("PRAGMA user_version = 4")
            }
            withDatabase(path) { db ->
                assertNotNull(db.campaignDao().findByKey(key.value))
                db.playerCrushDao().upsert(PlayerCrushEntity(key.value, "hero_a", 123L))
                assertTrue(db.playerCrushDao().isCrush(key.value, "hero_a"))
                assertEquals(listOf("hero_a"), db.playerCrushDao().findHeroIdsByCampaign(key.value))
                assertEquals(1, db.playerCrushDao().delete(key.value, "hero_a"))
                assertFalse(db.playerCrushDao().isCrush(key.value, "hero_a"))

                val services = Services(db)
                val crush = HeroId("hero_diaochan")
                val suitor = HeroId("hero_lubu")
                db.bridgeSessionDao().upsert(
                    db.bridgeSessionDao().requireSession(1L, key.value).copy(
                        latestRosterJson = ContractJson.encodeToString(
                            mapOf(hero.value to "Player", suitor.value to "Lu Bu", crush.value to "Diao Chan"),
                        ),
                    ),
                )
                val status = services.overview.setCrush(key.value, 1L, crush, true)
                assertNotNull(status)
                assertTrue(status.isCrush)
                assertTrue(services.overview.journal(key.value, 1L, crush).isCrush)

                val pair = HeroPair.of(suitor, crush)
                db.relationshipDao().upsert(
                    RelationshipEntity(
                        campaignKey = key.value,
                        heroAId = pair.heroA.value,
                        heroBId = pair.heroB.value,
                        gameDay = start.gameDay,
                        favor = 900,
                        favorBToA = 900,
                        stageAToB = RelationStage.GOOD_FRIEND,
                        stageBToA = RelationStage.GOOD_FRIEND,
                    ),
                )

                val nextMonth = GameDate(190, 4, 1)
                val roster = listOf(
                    HeroSnapshot(hero, "Player", gender = HeroGender.MALE, age = 25),
                    HeroSnapshot(suitor, "Lu Bu", gender = HeroGender.MALE, age = 28, traits = listOf("LikeWine")),
                    HeroSnapshot(crush, "Diao Chan", gender = HeroGender.FEMALE, age = 20, traits = listOf("LikeWine")),
                )
                services.ingestion.process(
                    BridgeSendEventsRequest(
                        campaignKey = key,
                        events = listOf(DayTickEvent(nextMonth, roster)),
                        sessionEpoch = 1L,
                        batchSequence = 1L,
                    ),
                )

                val prompt = services.queue.poll(key, 1L).commands.single() as PromptPlayerChoiceCommand
                assertEquals(4, prompt.choices.size)
                assertEquals("social.rival.choice.reject", prompt.choices[3].templateKey)

                services.ingestion.process(
                    BridgeSendEventsRequest(
                        campaignKey = key,
                        events = listOf(PlayerDecisionEvent(prompt.commandId, 3, nextMonth)),
                        sessionEpoch = 1L,
                        batchSequence = 2L,
                    ),
                )

                val pairAfter = assertNotNull(db.relationshipDao().findActivePair(key.value, pair.heroA.value, pair.heroB.value))
                assertTrue(db.socialBondDao().findByPair(key.value, pair.heroA.value, pair.heroB.value).isEmpty())
                assertEquals(RelationStage.GOOD_FRIEND, pairAfter.stageAToB)
                assertTrue(services.overview.journal(key.value, 1L, crush).recentEvents.any {
                    it.localizedDescription?.templateKey == "journal.rival_rejected" &&
                        it.primaryReason?.code == ReasonCode("RIVAL_REJECTED") &&
                        it.reasonDetails.isNotEmpty()
                })
                assertTrue(services.overview.journal(key.value, 1L, crush).isCrush)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun versionFiveMigratesToStructuredMemoryReasonColumnsPreservingLegacyRowsAndFts() = runTest {
        val directory = Files.createTempDirectory("reason-migration").toFile()
        val path = directory.resolve("memory.db").absolutePath
        try {
            val key = withDatabase(path) { db ->
                val key = Services(db).session.syncSession(sync(1, start)).campaignKey.value
                db.memoryDao().insert(
                    MemoryEntity(
                        campaignKey = key,
                        gameDay = start.gameDay,
                        source = MemorySource.MOD_SIMULATION,
                        category = MemoryCategory.SOCIAL,
                        content = "Legacy v5 social visit at Chenliu",
                    ),
                )
                key
            }

            BundledSQLiteDriver().open(path).use { connection ->
                connection.execSQL("ALTER TABLE memories DROP COLUMN primary_reason_code")
                connection.execSQL("ALTER TABLE memories DROP COLUMN reason_details_json")
                io.github.hvtklab.heroai.server.infra.database.downgradeV13TablesToVersion(connection, targetVersion = 5)
                connection.execSQL("PRAGMA user_version = 5")
            }

            withDatabase(path) { db ->
                val services = Services(db)
                val legacyEvents = services.overview.overview().recentEvents
                assertEquals(1, legacyEvents.size)
                assertEquals("Legacy v5 social visit at Chenliu", legacyEvents.single().description)
                assertNull(legacyEvents.single().primaryReason)
                assertTrue(legacyEvents.single().reasonDetails.isEmpty())
                assertEquals(1, db.memoryDao().searchActiveFts(key, "Chenliu").size)

                db.memoryDao().insert(
                    MemoryEntity(
                        campaignKey = key,
                        gameDay = later.gameDay,
                        source = MemorySource.MOD_SIMULATION,
                        category = MemoryCategory.MILESTONE,
                        content = "Sworn oath at Xiapi",
                        primaryReasonCode = "SWORN_FORMED",
                        reasonDetailsJson = ContractJson.encodeToString(listOf("points=1120", "compat=28")),
                    ),
                )

                val allEvents = services.overview.overview().recentEvents
                assertEquals(2, allEvents.size)
                assertEquals(ReasonCode("SWORN_FORMED"), allEvents.first().primaryReason?.code)
                assertEquals(
                    listOf(
                        SocialReasonDto(ReasonCode("POINTS"), mapOf("value" to "1120")),
                        SocialReasonDto(ReasonCode("COMPAT"), mapOf("value" to "28")),
                    ),
                    allEvents.first().reasonDetails,
                )
                assertEquals(1, db.memoryDao().searchActiveFts(key, "Xiapi").size)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun scenarioMatrixEnablesCuratedCaoPairsOnlyOnAll23VerifiedProfiles() {
        val anchors = listOf(
            FamilyEvidenceEdgeEntity(campaignKey = "k", ownerId = CaoTestData.CAO_CAO_ID, targetId = CaoTestData.CAO_SONG_ID, source = FamilyEvidenceSource.SCENARIO, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
            FamilyEvidenceEdgeEntity(campaignKey = "k", ownerId = CaoTestData.CAO_DE_ID, targetId = CaoTestData.CAO_SONG_ID, source = FamilyEvidenceSource.SCENARIO, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
            FamilyEvidenceEdgeEntity(campaignKey = "k", ownerId = CaoTestData.CAO_CAO_ID, targetId = CaoTestData.CAO_DE_ID, source = FamilyEvidenceSource.SCENARIO, slot = FamilyEvidenceSlot.SIBLINGS, role = FamilyEdgeRole.BROTHER, observedDay = 1),
            FamilyEvidenceEdgeEntity(campaignKey = "k", ownerId = CaoTestData.CAO_REN_ID, targetId = CaoTestData.CAO_CHUN_ID, source = FamilyEvidenceSource.SCENARIO, slot = FamilyEvidenceSlot.SIBLINGS, role = FamilyEdgeRole.BROTHER, observedDay = 1),
        )
        val sixNewPairs = listOf(
            CaoTestData.CAO_CAO_ID to CaoTestData.CAO_REN_ID,
            CaoTestData.CAO_CAO_ID to CaoTestData.CAO_CHUN_ID,
            CaoTestData.CAO_DE_ID to CaoTestData.CAO_REN_ID,
            CaoTestData.CAO_DE_ID to CaoTestData.CAO_CHUN_ID,
            CaoTestData.CAO_SONG_ID to CaoTestData.CAO_REN_ID,
            CaoTestData.CAO_SONG_ID to CaoTestData.CAO_CHUN_ID,
        )
        val nativeBaseline = PreparedFamilyEvidence.prepare("k", 10, anchors, scenarioId = null)
        for ((a, b) in sixNewPairs) {
            assertEquals(
                ProposalFamilyDecision.ALLOWED,
                ProposalEligibility.checkByIds(HeroId(a), HeroId(b), ProposalKind.SWORN, false, nativeBaseline).decision,
            )
        }

        // All 23 verified vanilla scenarios block all 6 core Cao pairs for all 3 actions even with deceased anchors outside roster.
        val caoProfile = CaoTestData.verifiedCaoProfile()
        assertEquals(23, VanillaCampaignVerifier.VERIFIED_VANILLA_SCENARIO_IDS.size)
        for (scenarioId in VanillaCampaignVerifier.VERIFIED_VANILLA_SCENARIO_IDS) {
            val prepared = PreparedFamilyEvidence.prepare("k", 10, anchors, scenarioId = scenarioId, scenarioProfile = caoProfile)
            assertTrue(prepared.verification?.verified == true, "Scenario $scenarioId must verify")
            for ((a, b) in sixNewPairs) {
                for (action in ProposalKind.entries) {
                    assertEquals(
                        ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP,
                        ProposalEligibility.checkByIds(HeroId(a), HeroId(b), action, false, prepared).decision,
                        "Expected $scenarioId to block $a <-> $b for $action",
                    )
                }
            }
        }

        // Unknown scenario and modified copy reusing S10102 fall back to native-only baseline.
        val unknownPrepared = PreparedFamilyEvidence.prepare("k", 10, anchors, scenarioId = "S_MOD_999")
        assertFalse(unknownPrepared.verification?.verified == true)
        val modifiedAnchors = anchors + FamilyEvidenceEdgeEntity(
            campaignKey = "k", ownerId = CaoTestData.CAO_REN_ID, targetId = "WJ_MOD_DAD",
            source = FamilyEvidenceSource.SCENARIO, slot = FamilyEvidenceSlot.FATHERS,
            role = FamilyEdgeRole.FATHER, observedDay = 1,
        )
        val modifiedPrepared = PreparedFamilyEvidence.prepare("k", 10, modifiedAnchors, scenarioId = "S10102", scenarioProfile = caoProfile)
        assertFalse(modifiedPrepared.verification?.verified == true)
        for ((a, b) in sixNewPairs) {
            assertEquals(
                ProposalEligibility.checkByIds(HeroId(a), HeroId(b), ProposalKind.CONFESS, false, nativeBaseline).decision,
                ProposalEligibility.checkByIds(HeroId(a), HeroId(b), ProposalKind.CONFESS, false, unknownPrepared).decision,
            )
            assertEquals(
                ProposalEligibility.checkByIds(HeroId(a), HeroId(b), ProposalKind.CONFESS, false, nativeBaseline).decision,
                ProposalEligibility.checkByIds(HeroId(a), HeroId(b), ProposalKind.CONFESS, false, modifiedPrepared).decision,
            )
        }
    }

    @Test
    fun guanduTickWithDeceasedAnchorsOutsideRosterStillRecordsAndBlocksCaoPairs() = runTest {
        val dir = Files.createTempDirectory("f1-guandu-deceased").toFile()
        try {
            withDatabase(dir.resolve("memory.db").absolutePath) { db ->
                val tx = RoomTransactionRunner(db)
                val session = SessionService(
                    db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                    pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
                    familyEvidenceDao = db.familyEvidenceDao(), organizationEvidenceDao = db.organizationEvidenceDao(),
                )
                val ingestion = GameEventProcessor(
                    db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                    BattleBondProcessor(), DailySocialProcessor(), MonthlyDecayProcessor(), tx,
                    pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
                    familyEvidenceDao = db.familyEvidenceDao(), organizationEvidenceDao = db.organizationEvidenceDao(),
                )
                val date = GameDate(200, 3, 1)
                val camp = CampaignRef(HeroId("WJ10001"), ScenarioId("S10102"), "Cao Cao", 155)
                val key = session.syncSession(
                    BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = camp, currentDate = date, playerHero = HeroRef(HeroId("WJ10001"), "Cao Cao"), sessionEpoch = 1),
                ).campaignKey
                val profile = CaoTestData.verifiedCaoProfile()
                // Only live Show heroes enter the playable roster (WJ10816 Cao De & WJ10819 Cao Song are deceased).
                val showHeroes = listOf(
                    HeroSnapshot(HeroId("WJ10001"), "Cao Cao"),
                    HeroSnapshot(HeroId("WJ10036"), "Cao Ren"),
                    HeroSnapshot(HeroId("WJ10137"), "Cao Chun"),
                )
                ingestion.process(
                    BridgeSendEventsRequest(
                        campaignKey = key,
                        events = listOf(DayTickEvent(date, showHeroes, deceasedHeroIds = setOf(HeroId("WJ10816"), HeroId("WJ10819")), scenarioProfile = profile)),
                        sessionEpoch = 1,
                        batchSequence = 1,
                    ),
                )
                val snap = db.familyEvidenceDao().snapshotAt(key.value, date.gameDay)
                // R2: absent/deceased runtime anchors are stored strictly under LIVE, never masquerading as SCENARIO.
                assertTrue(snap.edges.any { it.ownerId == "WJ10816" && it.source == FamilyEvidenceSource.LIVE })
                assertTrue(snap.edges.any { it.ownerId == "WJ10819" && it.source == FamilyEvidenceSource.LIVE })
                assertTrue(snap.edges.none { it.ownerId == "WJ10816" && it.source == FamilyEvidenceSource.SCENARIO })
                assertTrue(snap.edges.none { it.ownerId == "placeholder:cao-pei-common-ancestor" || it.targetId == "placeholder:cao-pei-common-ancestor" })
                val prepared = PreparedFamilyEvidence.prepare(
                    key.value, date.gameDay, snap.edges, snap.coverage,
                    scenarioId = "S10102", scenarioProfile = profile,
                )
                assertTrue(prepared.verification?.verified == true)
                for (action in ProposalKind.entries) {
                    assertEquals(
                        ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP,
                        ProposalEligibility.checkByIds(HeroId("WJ10001"), HeroId("WJ10036"), action, false, prepared).decision,
                    )
                    assertEquals(
                        ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP,
                        ProposalEligibility.checkByIds(HeroId("WJ10036"), HeroId("WJ10001"), action, false, prepared).decision,
                    )
                }
                // T14 (R6): Standalone Cao-anchor accept without proof (e.g. after session switch/rewind) defers.
                val caoRen = HeroId("WJ10036")
                val cmdId = CommandId("cmd-r6-cao-cousin")
                db.pendingChoiceDao().upsertAll(
                    listOf(
                        PendingChoiceEntity(
                            campaignKey = key.value,
                            commandId = cmdId.value,
                            gameDay = date.gameDay,
                            payloadJson = ContractJson.encodeToString<PendingChoiceContext>(
                                PendingChoiceContext.Proposal(cmdId, ProposalKind.SWORN, caoRen, "Cao Ren", effectivePoints = 1200, totalCompat = 24),
                            ),
                        ),
                    ),
                )
                // Standalone reply with SAME sessionEpoch=1 uses retained proof -> withdraws without bond!
                ingestion.process(
                    BridgeSendEventsRequest(
                        campaignKey = key,
                        events = listOf(PlayerDecisionEvent(cmdId, choiceIndex = 0, date = date)),
                        sessionEpoch = 1,
                        batchSequence = 2,
                    ),
                )
                assertTrue(db.pendingChoiceDao().findActiveUnresolved(key.value).isEmpty())
                assertNull(db.socialBondDao().findByPair(key.value, "WJ10001", "WJ10036").firstOrNull())

                // Rewind clears retained proof -> standalone accept on fresh offer stays pending (no bond granted).
                val freshCmd = CommandId("cmd-r6-fresh")
                db.pendingChoiceDao().upsertAll(
                    listOf(
                        PendingChoiceEntity(
                            campaignKey = key.value,
                            commandId = freshCmd.value,
                            gameDay = date.gameDay,
                            payloadJson = ContractJson.encodeToString<PendingChoiceContext>(
                                PendingChoiceContext.Proposal(freshCmd, ProposalKind.SWORN, caoRen, "Cao Ren", effectivePoints = 1200, totalCompat = 24),
                            ),
                        ),
                    ),
                )
                ingestion.scenarioProofs.clear()
                ingestion.process(
                    BridgeSendEventsRequest(
                        campaignKey = key,
                        events = listOf(PlayerDecisionEvent(freshCmd, choiceIndex = 0, date = date)),
                        sessionEpoch = 1,
                        batchSequence = 3,
                    ),
                )
                assertEquals(listOf(freshCmd.value), db.pendingChoiceDao().findActiveUnresolved(key.value).map { it.commandId })
                assertNull(db.socialBondDao().findByPair(key.value, "WJ10001", "WJ10036").firstOrNull())
                val modified = profile.copy(heroCatalogueSha256 = "modified")
                val next = GameDate(200, 3, 2)
                ingestion.process(BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1, batchSequence = 4,
                    events = listOf(DayTickEvent(next, showHeroes, scenarioProfile = modified),
                        PlayerDecisionEvent(freshCmd, choiceIndex = 0, date = date)),
                ))
                // The earlier reply must not consume the future mismatch.
                assertEquals(listOf(freshCmd.value), db.pendingChoiceDao().findActiveUnresolved(key.value).map { it.commandId })
                ingestion.process(BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1, batchSequence = 5,
                    events = listOf(PlayerDecisionEvent(freshCmd, choiceIndex = 0, date = next)),
                ))
                assertTrue(db.pendingChoiceDao().findActiveUnresolved(key.value).isEmpty())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun replyGuardChecksSamePackMembershipAcrossCaoXiahouSyntheticThirdCrossFamilyAndDecline() = runTest {
        val syntheticSun = CuratedGenealogyCatalogue(
            id = "sun-wu",
            version = "sun-wu-v1",
            familyName = "Sun of Wu",
            clanId = "GI999999",
            anchorHeroIds = setOf("WJ20001", "WJ20002"),
            links = listOf(
                CuratedParentLink(GenealogyNode.NativeHero("WJ20001"), GenealogyNode.Anonymous("placeholder:sun-p-1"), ParentalRole.FATHER),
                CuratedParentLink(GenealogyNode.NativeHero("WJ20002"), GenealogyNode.Anonymous("placeholder:sun-p-1"), ParentalRole.FATHER),
            ),
            sourceCitations = listOf("synthetic"),
            reviewNotes = "Synthetic third family for reply guard test.",
        )
        val packs = listOf(CaoTestData.CAO_PEI_FIXTURE, syntheticSun) +
            io.github.hvtklab.heroai.server.domain.social.feature.milestone.CuratedGenealogyRegistry.ALL_PACKS
                .filter { it.id == "xiahou-qiao" }

        suspend fun runReplyCase(
            playerId: String,
            partnerId: String,
            choiceIndex: Int,
            isLoveRival: Boolean = false,
            crushId: String = partnerId,
        ): Boolean {
            val dir = Files.createTempDirectory("reply-guard-$playerId-$partnerId").toFile()
            try {
                return withDatabase(dir.resolve("memory.db").absolutePath) { db ->
                    val tx = RoomTransactionRunner(db)
                    val session = SessionService(
                        db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                        pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
                        familyEvidenceDao = db.familyEvidenceDao(), organizationEvidenceDao = db.organizationEvidenceDao(),
                    )
                    val ingestion = GameEventProcessor(
                        db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                        BattleBondProcessor(), DailySocialProcessor(), MonthlyDecayProcessor(), tx,
                        pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
                        familyEvidenceDao = db.familyEvidenceDao(), organizationEvidenceDao = db.organizationEvidenceDao(),
                        curatedPacks = { packs },
                    )
                    val date = GameDate(200, 3, 1)
                    val key = session.syncSession(
                        BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                            campaign = CampaignRef(HeroId(playerId), ScenarioId("S10102"), "Player", 160),
                            currentDate = date,
                            playerHero = HeroRef(HeroId(playerId), "Player"),
                            sessionEpoch = 1,
                        ),
                    ).campaignKey
                    val cmdId = CommandId("cmd-guard-$playerId-$partnerId-$choiceIndex-$isLoveRival")
                    val payload = if (isLoveRival) {
                        PendingChoiceContext.LoveRival(
                            commandId = cmdId,
                            suitorId = HeroId(partnerId),
                            suitorName = "Suitor",
                            crushId = HeroId(crushId),
                            crushName = "Crush",
                            isMarriage = false,
                            pairPoints = 1000,
                            totalCompat = 20,
                            contestMode = RivalContestMode.DEBATE,
                            contestModeLabel = "Debate",
                            playerContestScore = 80,
                            suitorContestScore = 70,
                            playerBaseCompat = 10,
                            playerCrushFavor = 900,
                        )
                    } else {
                        PendingChoiceContext.Proposal(cmdId, ProposalKind.SWORN, HeroId(partnerId), "Partner", effectivePoints = 1200, totalCompat = 24)
                    }
                    db.pendingChoiceDao().upsertAll(
                        listOf(
                            PendingChoiceEntity(
                                campaignKey = key.value,
                                commandId = cmdId.value,
                                gameDay = date.gameDay,
                                payloadJson = ContractJson.encodeToString<PendingChoiceContext>(payload),
                            ),
                        ),
                    )
                    ingestion.process(
                        BridgeSendEventsRequest(
                            campaignKey = key,
                            events = listOf(PlayerDecisionEvent(cmdId, choiceIndex = choiceIndex, date = date)),
                            sessionEpoch = 1,
                            batchSequence = 1,
                        ),
                    )
                    db.pendingChoiceDao().findActiveUnresolved(key.value).isNotEmpty()
                }
            } finally {
                dir.deleteRecursively()
            }
        }

        // Same-pack acceptances and love-rival replies without proof MUST stay pending.
        assertTrue(runReplyCase(CaoTestData.CAO_CAO_ID, CaoTestData.CAO_REN_ID, choiceIndex = 0), "Cao pair must stay pending")
        assertTrue(runReplyCase("WJ10034", "WJ10035", choiceIndex = 0), "Xiahou pair must stay pending")
        assertTrue(runReplyCase("WJ20001", "WJ20002", choiceIndex = 0), "Synthetic third family must stay pending")
        assertTrue(runReplyCase(CaoTestData.CAO_CAO_ID, CaoTestData.CAO_REN_ID, choiceIndex = 1, isLoveRival = true), "LoveRival same-pack must stay pending")

        // Cross-family pair (Cao <-> Xiahou) and ordinary decline MUST NOT be deferred by the guard.
        assertFalse(runReplyCase(CaoTestData.CAO_CAO_ID, "WJ10034", choiceIndex = 0), "Cross-family pair must not be deferred")
        assertFalse(runReplyCase(CaoTestData.CAO_CAO_ID, CaoTestData.CAO_REN_ID, choiceIndex = 1), "Ordinary decline must not be deferred")
    }

    @Test
    fun mergeSameTickProfileCombinesDeduplicatesAndIsolatesConflictingDuplicates() = runTest {
        val dir = Files.createTempDirectory("merge-same-tick").toFile()
        try {
            withDatabase(dir.resolve("memory.db").absolutePath) { db ->
                val tx = RoomTransactionRunner(db)
                val session = SessionService(
                    db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
                    pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
                    familyEvidenceDao = db.familyEvidenceDao(), organizationEvidenceDao = db.organizationEvidenceDao(),
                )
                val ingestion = GameEventProcessor(
                    db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
                    BattleBondProcessor(), DailySocialProcessor(), MonthlyDecayProcessor(), tx,
                    pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
                    familyEvidenceDao = db.familyEvidenceDao(), organizationEvidenceDao = db.organizationEvidenceDao(),
                )
                val date = GameDate(200, 3, 1)
                val key = session.syncSession(
                    BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                        campaign = CampaignRef(HeroId("WJ10001"), ScenarioId("S10102"), "Cao Cao", 155),
                        currentDate = date,
                        playerHero = HeroRef(HeroId("WJ10001"), "Cao Cao"),
                        sessionEpoch = 1,
                    ),
                ).campaignKey

                val full = CaoTestData.caoAnchorFamilies() + CaoTestData.xiahouAnchorFamilies()
                val livingCao = listOf(
                    HeroSnapshot(
                        HeroId(CaoTestData.CAO_CAO_ID), "Cao Cao",
                        nativeSocial = NativeSocialSnapshot(liveFamily = full.getValue(HeroId(CaoTestData.CAO_CAO_ID))),
                    ),
                    HeroSnapshot(
                        HeroId(CaoTestData.CAO_REN_ID), "Cao Ren",
                        nativeSocial = NativeSocialSnapshot(liveFamily = full.getValue(HeroId(CaoTestData.CAO_REN_ID))),
                    ),
                    // Equal duplicate in liveFamily + off-roster anchorFamilies deduplicates cleanly.
                    HeroSnapshot(
                        HeroId(CaoTestData.CAO_XIU_ID), "Cao Xiu",
                        nativeSocial = NativeSocialSnapshot(liveFamily = full.getValue(HeroId(CaoTestData.CAO_XIU_ID))),
                    ),
                )
                val offRoster = full.toMutableMap().apply {
                    remove(HeroId(CaoTestData.CAO_CAO_ID))
                    remove(HeroId(CaoTestData.CAO_REN_ID))
                }
                val profile1 = CaoTestData.verifiedCaoProfile(overrideAnchors = offRoster)
                ingestion.process(
                    BridgeSendEventsRequest(
                        campaignKey = key,
                        events = listOf(DayTickEvent(date, livingCao, scenarioProfile = profile1)),
                        sessionEpoch = 1,
                        batchSequence = 1,
                    ),
                )
                val snap1 = db.familyEvidenceDao().snapshotAt(key.value, date.gameDay)
                val prepared1 = PreparedFamilyEvidence.prepare(
                    key.value, date.gameDay, snap1.edges, snap1.coverage,
                    scenarioId = "S10102", scenarioProfile = ingestion.scenarioProofs.forCampaign(key.value)?.profile,
                )
                assertTrue(prepared1.verification?.verified == true)
                assertTrue(prepared1.verification.catalogues.map { it.version }.containsAll(listOf("cao-pei-v1", "xiahou-qiao-v1")))

                // Conflicting duplicate for Cao Xiu rejects ONLY Cao while Xiahou stays verified.
                val date2 = GameDate(200, 3, 2)
                val conflictHeroes = livingCao.dropLast(1) + HeroSnapshot(
                    HeroId(CaoTestData.CAO_XIU_ID), "Cao Xiu",
                    nativeSocial = NativeSocialSnapshot(
                        liveFamily = CaoTestData.emptySnap.copy(fathers = setOf(HeroId("WJ99999"))),
                    ),
                )
                ingestion.process(
                    BridgeSendEventsRequest(
                        campaignKey = key,
                        events = listOf(DayTickEvent(date2, conflictHeroes, scenarioProfile = profile1)),
                        sessionEpoch = 1,
                        batchSequence = 2,
                    ),
                )
                val snap2 = db.familyEvidenceDao().snapshotAt(key.value, date2.gameDay)
                val prepared2 = PreparedFamilyEvidence.prepare(
                    key.value, date2.gameDay, snap2.edges, snap2.coverage,
                    scenarioId = "S10102", scenarioProfile = ingestion.scenarioProofs.forCampaign(key.value)?.profile,
                )
                assertTrue(prepared2.verification?.verified == true)
                val versions2 = prepared2.verification.catalogues.map { it.version }
                assertTrue("xiahou-qiao-v1" in versions2)
                assertFalse("cao-pei-v1" in versions2, "Conflicting duplicate on Cao Xiu must reject only Cao")

                // Incomplete liveFamily (missing from off-roster too) disables only Cao.
                val date3 = GameDate(200, 3, 3)
                val incompleteHeroes = listOf(
                    HeroSnapshot(
                        HeroId(CaoTestData.CAO_CAO_ID), "Cao Cao",
                        nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot()),
                    ),
                )
                ingestion.process(
                    BridgeSendEventsRequest(
                        campaignKey = key,
                        events = listOf(DayTickEvent(date3, incompleteHeroes, scenarioProfile = profile1)),
                        sessionEpoch = 1,
                        batchSequence = 3,
                    ),
                )
                val snap3 = db.familyEvidenceDao().snapshotAt(key.value, date3.gameDay)
                val prepared3 = PreparedFamilyEvidence.prepare(
                    key.value, date3.gameDay, snap3.edges, snap3.coverage,
                    scenarioId = "S10102", scenarioProfile = ingestion.scenarioProofs.forCampaign(key.value)?.profile,
                )
                val versions3 = prepared3.verification?.catalogues?.map { it.version }.orEmpty()
                assertTrue("xiahou-qiao-v1" in versions3)
                assertFalse("cao-pei-v1" in versions3)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun sync(epoch: Long, date: GameDate, scenario: String = "first") = BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
        campaign = CampaignRef(hero, ScenarioId(scenario), "Player", 157),
        currentDate = date,
        playerHero = HeroRef(hero, "Player"),
        sessionEpoch = epoch,
    )

    private inline fun <T> withDatabase(path: String, block: (HeroAiDatabase) -> T): T {
        val database = openHeroAiDatabase(path)
        try {
            return block(database)
        } finally {
            database.close()
        }
    }

    private class Services(db: HeroAiDatabase) {
        private val tx = RoomTransactionRunner(db)
        val session = SessionService(
            db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
            pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
            bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(),
        )
        val ingestion = GameEventProcessor(
            db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
            BattleBondProcessor(), DailySocialProcessor(), MonthlyDecayProcessor(), tx,
            pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
            bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(),
            playerCrushDao = db.playerCrushDao(),
        )
        val queue = CommandQueueService(db.pendingCommandDao(), tx, db.bridgeSessionDao(), db.campaignDao())
        val overview = SocialOverviewService(
            session, db.bridgeSessionDao(), db.relationshipDao(), db.memoryDao(), tx, db.playerCrushDao(),
            socialBondDao = db.socialBondDao(),
        )
    }
}
