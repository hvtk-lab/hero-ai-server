package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.event.PlayerDecisionEvent
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroStats
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.session.ContractProtocol
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.api.config.heroAiModule
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MilestoneEligibility
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MonthlyMajorEventsProcessor
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceType
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.model.EvidenceCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.entity.PendingChoiceEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PlayerCrushEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Targeted regression suite for R1a (third-party romance guard), R1b (unified Crush verdict),
 * and R1c (rejecting nonempty unclassifiedRomance with null romance map before DB mutation).
 */
class Review81R1aToR1cRegressionTest {
    private val z = HeroId("h_z")
    private val w = HeroId("h_w")
    private val c = HeroId("h_c")
    private val player = HeroId("h_p")
    private val targetQ = HeroId("h_q")

    private val alwaysZeroRandom = object : Random() {
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextInt(until: Int): Int = 0
    }

    private fun uSnapshot(target: HeroId) = NativeBondSnapshot(
        sworn = emptySet(),
        romance = emptyMap(),
        spouse = emptySet(),
        unclassifiedRomance = setOf(target),
    )

    private fun emptySnapshot() = NativeBondSnapshot(
        sworn = emptySet(),
        romance = emptyMap(),
        spouse = emptySet(),
    )

    private fun makeHero(id: HeroId, gender: HeroGender, bonds: NativeBondSnapshot?) = HeroSnapshot(
        heroId = id,
        name = id.value,
        factionId = FactionId("shu"),
        age = 25,
        gender = gender,
        stats = HeroStats(charm = 98, valor = 95),
        traits = listOf("LikeWine", "LikeForce"),
        nativeSocial = bonds?.let { NativeSocialSnapshot(bonds = it) },
    )

    @Test
    fun r1a_1_to_r1a_4_thirdPartyUnclassifiedRomanceBlocksMonthlyRomanceInBothDirections() {
        val pairZC = HeroPair.of(z, c)
        val highRel = Relationship(
            pair = pairZC,
            aToB = DirectionalStance(metrics = RelationMetrics(favor = 1450)),
            bToA = DirectionalStance(metrics = RelationMetrics(favor = 1450)),
            compatibility = DynamicCompatibility(battle = 16, social = 5),
        )
        val working = mapOf(pairZC to highRel)
        val date = GameDate(190, 6, 1)

        val cases = listOf(
            // R1a.1: Z <-> W mutual U, C empty.
            listOf(
                makeHero(z, HeroGender.MALE, uSnapshot(w)),
                makeHero(w, HeroGender.FEMALE, uSnapshot(z)),
                makeHero(c, HeroGender.FEMALE, emptySnapshot()),
            ),
            // R1a.2: One-way Z -> W only.
            listOf(
                makeHero(z, HeroGender.MALE, uSnapshot(w)),
                makeHero(w, HeroGender.FEMALE, emptySnapshot()),
                makeHero(c, HeroGender.FEMALE, emptySnapshot()),
            ),
            // R1a.2: One-way W -> Z only (reversed roster order).
            listOf(
                makeHero(c, HeroGender.FEMALE, emptySnapshot()),
                makeHero(w, HeroGender.FEMALE, uSnapshot(z)),
                makeHero(z, HeroGender.MALE, emptySnapshot()),
            ),
            // R1a.2: Third party on C's side (C <-> W).
            listOf(
                makeHero(z, HeroGender.MALE, emptySnapshot()),
                makeHero(w, HeroGender.MALE, uSnapshot(c)),
                makeHero(c, HeroGender.FEMALE, uSnapshot(w)),
            ),
        )

        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = alwaysZeroRandom,
            nextCommandId = { CommandId("cmd-r1a-${++seq}") },
        )

        for (heroes in cases) {
            val idx = MilestoneEligibility.indexNativeRomancePartners(heroes)
            val heroZ = heroes.single { it.heroId == z }
            val heroC = heroes.single { it.heroId == c }
            assertFalse(
                MilestoneEligibility.partnersAvailable(heroZ, heroC, null, working, nativeRomancePartnersByHero = idx),
                "Expected partnersAvailable(Z, C) == false when third-party U exists",
            )
            val result = processor.process(
                event = DayTickEvent(date = date, heroes = heroes),
                existingRelationships = working,
                playerHeroId = null,
            )
            val romanceCmds = result.commands
                .filterIsInstance<SetRelationCommand>()
                .filter { it.pair == pairZC && it.relation != BondType.SWORN_BOND }
            assertTrue(romanceCmds.isEmpty(), "Must not emit BELOVED/LOVER/SPOUSE for Z-C when third-party U exists, got $romanceCmds")
        }

        // Control: Z explicitly reports no romance.
        val controlHeroes = listOf(
            makeHero(z, HeroGender.MALE, emptySnapshot()),
            makeHero(c, HeroGender.FEMALE, emptySnapshot()),
        )
        val controlResult = processor.process(
            event = DayTickEvent(date = date, heroes = controlHeroes),
            existingRelationships = working,
            playerHeroId = null,
        )
        val controlRomance = controlResult.commands
            .filterIsInstance<SetRelationCommand>()
            .filter { it.pair == pairZC && it.relation != BondType.SWORN_BOND }
        assertTrue(controlRomance.isNotEmpty(), "Control without third-party romance must form romance")
    }

    @Test
    fun r1a_4_offRosterPartnerBlocksMonthlyRomanceUntilConfirmedDead() {
        val pair = HeroPair.of(z, c)
        val heroes = listOf(
            makeHero(z, HeroGender.MALE, uSnapshot(w)),
            makeHero(c, HeroGender.FEMALE, emptySnapshot()),
        )
        val strong = Relationship(
            pair = pair,
            metrics = RelationMetrics(favor = 1450),
            compatibility = DynamicCompatibility(battle = 16, social = 5),
        )
        fun romance(deceased: Set<HeroId>?) = MonthlyMajorEventsProcessor(random = alwaysZeroRandom)
            .process(
                event = DayTickEvent(GameDate(190, 6, 1), heroes, deceasedHeroIds = deceased),
                existingRelationships = mapOf(pair to strong),
                playerHeroId = null,
            ).commands.filterIsInstance<SetRelationCommand>()
            .filter { it.pair == pair && it.relation != BondType.SWORN_BOND }
            .map { it.relation }

        assertEquals(emptyList(), romance(emptySet()))
        assertEquals(emptyList(), romance(null))
        assertEquals(listOf(BondType.SPOUSE), romance(setOf(w)))
    }

    @Test
    fun r1a_4_offRosterPartnerDefersConfessionWithoutSideEffects() = runTest {
        checkConfession(includePartner = false)
    }

    @Test
    fun r1a_5_pendingProposalReplyIsDeferredWhenNpcAcquiresThirdPartyUnclassifiedRomance() = runTest {
        checkConfession(includePartner = true)
    }

    @Test
    fun r1a_4_confirmedDeathAllowsConfessionDespiteStaleNativeReference() = runTest {
        checkConfession(includePartner = false, confirmedDead = true)
    }

    private suspend fun checkConfession(includePartner: Boolean, confirmedDead: Boolean = false) {
        val dir = Files.createTempDirectory("r1a-5-reply").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), transactionRunner = tx, pendingChoiceDao = db.pendingChoiceDao(),
                bridgeSessionDao = db.bridgeSessionDao(), bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(),
            )
            val ingestion = EventIngestionService(
                campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), battleBondProcessor = BattleBondProcessor(),
                dailySocialProcessor = DailySocialProcessor(), monthlyDecayProcessor = MonthlyDecayProcessor(),
                transactionRunner = tx, pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
                bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(),
                heroDirectoryDao = db.heroDirectoryDao(),
            )
            val d1 = GameDate(195, 1, 1)
            val key = session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("S1"), "P", 170),
                    currentDate = d1, playerHero = HeroRef(player, "P"), sessionEpoch = 1L,
                ),
            ).campaignKey

            // Pending CONFESS proposal from targetQ to player.
            val proposal = PendingChoiceContext.Proposal(
                commandId = CommandId("cmd-confess-q"),
                kind = ProposalKind.CONFESS,
                npcId = targetQ,
                npcName = "Q",
                effectivePoints = 1100,
                totalCompat = 90,
            )
            db.pendingChoiceDao().upsertAll(
                listOf(PendingChoiceEntity(key.value, "cmd-confess-q", d1.gameDay, ContractJson.encodeToString<PendingChoiceContext>(proposal))),
            )

            // Before player accepts, targetQ acquires unclassified romance with third-party W.
            ingestion.ingest(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = d1,
                            heroes = listOfNotNull(
                                makeHero(player, HeroGender.MALE, emptySnapshot()),
                                makeHero(targetQ, HeroGender.FEMALE, uSnapshot(w)),
                                if (includePartner) makeHero(w, HeroGender.MALE, uSnapshot(targetQ)) else null,
                            ),
                            deceasedHeroIds = if (confirmedDead) setOf(w) else null,
                        ),
                    ),
                ),
            )

            // Accept in a later batch, using persisted evidence.
            ingestion.ingest(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(PlayerDecisionEvent(CommandId("cmd-confess-q"), 0, GameDate(195, 1, 2))),
                ),
            )
            val pending = db.pendingChoiceDao().findUnresolvedByCommandId(key.value, "cmd-confess-q")
            val commands = db.pendingCommandDao().findUnacked(key.value)
                .mapNotNull { decodeStoredCommand(it.payloadJson) as? SetRelationCommand }
            if (confirmedDead) {
                assertNull(pending)
                assertEquals(BondType.BELOVED, commands.single().relation)
            } else {
                assertNotNull(pending)
                assertTrue(commands.isEmpty())
                assertTrue(db.memoryDao().findActiveByCampaign(key.value).isEmpty())
            }
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun r1b_1_to_r1b_5_journalSetCrushAndDayTickShareExactVerdictForUnclassifiedRomance() = runTest {
        val dir = Files.createTempDirectory("r1b-crush").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), transactionRunner = tx, pendingChoiceDao = db.pendingChoiceDao(),
                bridgeSessionDao = db.bridgeSessionDao(), bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(),
            )
            val ingestion = EventIngestionService(
                campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), battleBondProcessor = BattleBondProcessor(),
                dailySocialProcessor = DailySocialProcessor(), monthlyDecayProcessor = MonthlyDecayProcessor(),
                transactionRunner = tx, pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
                playerCrushDao = db.playerCrushDao(), bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(),
            )
            val overview = SocialOverviewService(
                sessionService = session, bridgeSessionDao = db.bridgeSessionDao(), relationshipDao = db.relationshipDao(),
                memoryDao = db.memoryDao(), transactionRunner = tx, playerCrushDao = db.playerCrushDao(),
                socialBondDao = db.socialBondDao(), familyEvidenceDao = db.familyEvidenceDao(),
                organizationEvidenceDao = db.organizationEvidenceDao(), heroDirectoryDao = db.heroDirectoryDao(),
                bondEvidenceDao = db.bondEvidenceDao(),
            )

            val d1 = GameDate(195, 1, 1)
            val d2 = GameDate(195, 1, 2)
            val d3 = GameDate(195, 1, 3)
            val key = session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("S1"), "P", 170),
                    currentDate = d1, playerHero = HeroRef(player, "P"), sessionEpoch = 1L,
                ),
            ).campaignKey

            // R1b.1: U(P, Q) and U(Q, P) -> journal.canMarkCrush == false, setCrush(true) rejected, DAO empty.
            ingestion.ingest(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 1L,
                    events = listOf(
                        DayTickEvent(
                            date = d1,
                            heroes = listOf(
                                makeHero(player, HeroGender.MALE, uSnapshot(targetQ)),
                                makeHero(targetQ, HeroGender.FEMALE, uSnapshot(player)),
                                makeHero(w, HeroGender.FEMALE, emptySnapshot()),
                            ),
                        ),
                    ),
                ),
            )
            assertFalse(overview.journal(key.value, 1L, targetQ).canMarkCrush)
            assertNull(overview.setCrush(key.value, 1L, targetQ, isCrush = true))
            assertTrue(db.playerCrushDao().findHeroIdsByCampaign(key.value).isEmpty())

            // R1b.3: Pre-seeded crush is swept once when U is present; unmark still works.
            db.playerCrushDao().upsert(PlayerCrushEntity(key.value, targetQ.value, 1L))
            ingestion.ingest(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 2L,
                    events = listOf(
                        DayTickEvent(
                            date = d2,
                            heroes = listOf(
                                makeHero(player, HeroGender.MALE, uSnapshot(targetQ)),
                                makeHero(targetQ, HeroGender.FEMALE, uSnapshot(player)),
                            ),
                        ),
                    ),
                ),
            )
            assertTrue(db.playerCrushDao().findHeroIdsByCampaign(key.value).isEmpty())

            // R1b.4 & R1b.5: U(P, Q) ends via full EMPTY capture, while Q <-> W has U -> P CAN mark Q!
            ingestion.ingest(
                BridgeSendEventsRequest(
                    campaignKey = key, sessionEpoch = 1L, batchSequence = 3L,
                    events = listOf(
                        DayTickEvent(
                            date = d3,
                            heroes = listOf(
                                makeHero(player, HeroGender.MALE, emptySnapshot()),
                                makeHero(targetQ, HeroGender.FEMALE, uSnapshot(w)),
                                makeHero(w, HeroGender.MALE, uSnapshot(targetQ)),
                            ),
                        ),
                    ),
                ),
            )
            assertTrue(overview.journal(key.value, 1L, targetQ).canMarkCrush)
            val marked = overview.setCrush(key.value, 1L, targetQ, isCrush = true)
            assertNotNull(marked)
            assertTrue(marked.isCrush)

            // R1b.5: Rewind back to d2 (before U(P, Q) closed) -> canMarkCrush == false and setCrush(true) blocked again.
            session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("S1"), "P", 170),
                    currentDate = d2, playerHero = HeroRef(player, "P"), sessionEpoch = 2L,
                ),
            )
            assertFalse(overview.journal(key.value, 2L, targetQ).canMarkCrush)
            assertNull(overview.setCrush(key.value, 2L, targetQ, isCrush = true))
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun r1c_1_to_r1c_3_httpRejectsNullRomanceWithUnclassifiedWithoutMutatingEdgesAndAllowsRetry() = testApplication {
        val dir = Files.createTempDirectory("r1c-http").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), transactionRunner = tx, pendingChoiceDao = db.pendingChoiceDao(),
                bridgeSessionDao = db.bridgeSessionDao(), bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(),
            )
            val ingestion = EventIngestionService(
                campaignDao = db.campaignDao(), memoryDao = db.memoryDao(), relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), battleBondProcessor = BattleBondProcessor(),
                dailySocialProcessor = DailySocialProcessor(), monthlyDecayProcessor = MonthlyDecayProcessor(),
                transactionRunner = tx, pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
                bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(),
            )
            val queue = CommandQueueService(
                socialBonds = db.socialBondDao(), relationships = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(), transactionRunner = tx,
                bridgeSessionDao = db.bridgeSessionDao(), campaignDao = db.campaignDao(),
            )
            val overview = SocialOverviewService(
                sessionService = session, bridgeSessionDao = db.bridgeSessionDao(), relationshipDao = db.relationshipDao(),
                memoryDao = db.memoryDao(), transactionRunner = tx, playerCrushDao = db.playerCrushDao(),
                socialBondDao = db.socialBondDao(), bondEvidenceDao = db.bondEvidenceDao(),
            )
            application {
                heroAiModule(session, ingestion, queue, overview)
            }

            val d13 = GameDate(195, 1, 13)
            val key = session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("S1"), "P", 170),
                    currentDate = d13, playerHero = HeroRef(player, "P"), sessionEpoch = 1L,
                ),
            ).campaignKey

            // Day 13: valid romance = {"h_c": "LOVER"}.
            val day13Resp = client.post("/api/v1/events/batch") {
                contentType(ContentType.Application.Json)
                setBody(
                    """{
                        "schemaVersion": ${ContractProtocol.VERSION},
                        "campaignKey": "${key.value}",
                        "sessionEpoch": 1,
                        "batchSequence": 1,
                        "events": [{
                            "type": "day_tick",
                            "date": {"year": 195, "month": 1, "day": 13},
                            "heroes": [{
                                "heroId": "h_z", "name": "Z",
                                "nativeSocial": {"bonds": {"sworn": [], "romance": {"h_c": "LOVER"}, "spouse": []}}
                            }]
                        }]
                    }""",
                )
            }
            assertEquals(HttpStatusCode.Accepted, day13Resp.status)
            val edgeBefore = db.bondEvidenceDao().findActiveEdgesByCampaign(key.value).single()
            assertEquals(BondEvidenceType.LOVER, edgeBefore.bondType)
            assertEquals("h_c", edgeBefore.targetId)

            // R1c.1: Day 14 malformed payload (romance: null + nonempty unclassifiedRomance) -> 400 Bad Request, zero DB mutation!
            val badDay14 = client.post("/api/v1/events/batch") {
                contentType(ContentType.Application.Json)
                setBody(
                    """{
                        "schemaVersion": ${ContractProtocol.VERSION},
                        "campaignKey": "${key.value}",
                        "sessionEpoch": 1,
                        "batchSequence": 2,
                        "events": [{
                            "type": "day_tick",
                            "date": {"year": 195, "month": 1, "day": 14},
                            "heroes": [{
                                "heroId": "h_z", "name": "Z",
                                "nativeSocial": {"bonds": {"romance": null, "unclassifiedRomance": ["h_w"]}}
                            }]
                        }]
                    }""",
                )
            }
            assertEquals(HttpStatusCode.BadRequest, badDay14.status)
            val edgesAfterBad = db.bondEvidenceDao().findActiveEdgesByCampaign(key.value)
            assertEquals(1, edgesAfterBad.size)
            assertEquals(edgeBefore.id, edgesAfterBad.single().id)
            assertNull(edgesAfterBad.single().endedDay)
            assertEquals(1L, db.bridgeSessionDao().active()!!.batchSequence)

            // R1c.3: Retry same batchSequence=2 with complete romance map {"h_c":"LOVER"} + unclassifiedRomance ["h_w"].
            val retryDay14 = client.post("/api/v1/events/batch") {
                contentType(ContentType.Application.Json)
                setBody(
                    """{
                        "schemaVersion": ${ContractProtocol.VERSION},
                        "campaignKey": "${key.value}",
                        "sessionEpoch": 1,
                        "batchSequence": 2,
                        "events": [{
                            "type": "day_tick",
                            "date": {"year": 195, "month": 1, "day": 14},
                            "heroes": [{
                                "heroId": "h_z", "name": "Z",
                                "nativeSocial": {"bonds": {"sworn": [], "romance": {"h_c": "LOVER"}, "spouse": [], "unclassifiedRomance": ["h_w"]}}
                            }]
                        }]
                    }""",
                )
            }
            assertEquals(HttpStatusCode.Accepted, retryDay14.status)
            val edgesAfterRetry = db.bondEvidenceDao().findActiveEdgesByCampaign(key.value)
            assertEquals(2, edgesAfterRetry.size)
            assertTrue(edgesAfterRetry.any { it.id == edgeBefore.id && it.targetId == "h_c" && it.bondType == BondEvidenceType.LOVER })
            assertTrue(edgesAfterRetry.any { it.targetId == "h_w" && it.bondType == BondEvidenceType.ROMANCE_UNCLASSIFIED })
            assertEquals(
                EvidenceCoverageStatus.PRESENT,
                db.bondEvidenceDao().findLatestCoverageAt(key.value, GameDate(195, 1, 14).gameDay)
                    .single { it.ownerId == "h_z" && it.slot == BondEvidenceSlot.ROMANCE }.status,
            )
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }
}
