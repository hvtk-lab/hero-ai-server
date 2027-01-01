package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerMetrics
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerRelationship
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationLevel
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationStatus
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class SpecialRelationReconcilerTest {
    private val player = HeroId("WJ10028")
    private val wuGuotai = HeroId("WJ10039")
    private val sunJianDead = HeroId("WJ10038")
    private val liuBei = HeroId("WJ10001")
    private val liuShan = HeroId("WJ10002")

    @Test
    fun tracksDirectedKinshipMarriageHistoryDeadSpouseLifecycleAndSessionRewind() = runTest {
        val dir = Files.createTempDirectory("special-relations").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
                pendingChoiceDao = db.pendingChoiceDao(),
                bridgeSessionDao = db.bridgeSessionDao(),
                specialRelationDao = db.specialRelationDao(),
            )
            val ingestion = EventIngestionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                battleBondProcessor = BattleBondProcessor(),
                dailySocialProcessor = DailySocialProcessor(),
                monthlyDecayProcessor = MonthlyDecayProcessor(),
                transactionRunner = tx,
                pendingChoiceDao = db.pendingChoiceDao(),
                bridgeSessionDao = db.bridgeSessionDao(),
                specialRelationDao = db.specialRelationDao(),
            )

            val day1 = GameDate(195, 1, 1)
            val sync1 = session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(player, ScenarioId("S10202"), "Lu Su", 172),
                    currentDate = day1,
                    playerHero = HeroRef(player, "Lu Su"),
                    sessionEpoch = 1L,
                ),
            )
            val key = sync1.campaignKey

            // Tick 1: Directed kinship (Liu Bei <-> Liu Shan) + historical dead spouse (Wu Guotai -> Sun Jian)
            // + Wu Guotai is player's BELOVED (stage GIRLFRIEND overrides romance-dict LOVER).
            val tick1Heroes = listOf(
                HeroSnapshot(player, "Lu Su", nativeSocial = NativeSocialSnapshot(specialRelations = emptyMap())),
                HeroSnapshot(
                    wuGuotai,
                    "Wu Guotai",
                    nativeSocial = NativeSocialSnapshot(
                        playerRelationship = NativePlayerRelationship(
                            NativeRelationStage(RelationStage.GIRLFRIEND),
                            NativeRelationLevel(RelationLevel.BONDED),
                            NativePlayerMetrics(900, 100, 100, 100),
                            1200,
                        ),
                        specialRelations = mapOf(
                            sunJianDead to SpecialRelationType.SPOUSE,
                            player to SpecialRelationType.LOVER,
                        ),
                    ),
                ),
                HeroSnapshot(
                    liuBei,
                    "Liu Bei",
                    nativeSocial = NativeSocialSnapshot(specialRelations = mapOf(liuShan to SpecialRelationType.CHILD)),
                ),
                HeroSnapshot(
                    liuShan,
                    "Liu Shan",
                    nativeSocial = NativeSocialSnapshot(specialRelations = mapOf(liuBei to SpecialRelationType.FATHER)),
                ),
            )
            ingestion.ingest(
                BridgeSendEventsRequest(
                    campaignKey = key,
                    events = listOf(DayTickEvent(day1, tick1Heroes)),
                    sessionEpoch = 1L,
                    batchSequence = 1L,
                ),
            )

            // Verify directed kinship roles are preserved in opposite directions
            val beiRows = db.specialRelationDao().findByOwner(key.value, liuBei.value)
            val shanRows = db.specialRelationDao().findByOwner(key.value, liuShan.value)
            assertEquals(SpecialRelationType.CHILD, beiRows.single().role)
            assertEquals(liuShan.value, beiRows.single().partnerId)
            assertEquals(SpecialRelationType.FATHER, shanRows.single().role)
            assertEquals(liuBei.value, shanRows.single().partnerId)

            // Verify dead historical spouse recorded as ENDED / PARTNER_DIED and player bond recorded as ACTIVE BELOVED
            val wuRowsDay1 = db.specialRelationDao().findByOwner(key.value, wuGuotai.value)
            assertEquals(2, wuRowsDay1.size)
            val sunJianRow = wuRowsDay1.single { it.partnerId == sunJianDead.value }
            assertEquals(SpecialRelationType.SPOUSE, sunJianRow.role)
            assertEquals(SpecialRelationStatus.ENDED, sunJianRow.status)
            assertEquals(SpecialRelationEndReason.PARTNER_DIED, sunJianRow.endReason)
            val belovedRow = wuRowsDay1.single { it.partnerId == player.value }
            assertEquals(SpecialRelationType.BELOVED, belovedRow.role)
            assertEquals(SpecialRelationStatus.ACTIVE, belovedRow.status)
            assertEquals(1, db.specialRelationDao().countByOwnerAndRole(key.value, wuGuotai.value, SpecialRelationType.SPOUSE))

            // Tick 2 (day 10): Wu Guotai marries player -> BELOVED becomes ENDED/SUPERSEDED, new ACTIVE SPOUSE created
            // (and dead spouse row is idempotent, not duplicated). Total SPOUSE count becomes 2!
            val day2 = GameDate(195, 1, 10)
            val tick2Heroes = tick1Heroes.map { hero ->
                if (hero.heroId != wuGuotai) hero
                else hero.copy(
                    nativeSocial = NativeSocialSnapshot(
                        playerRelationship = NativePlayerRelationship(
                            NativeRelationStage(RelationStage.COUPLE),
                            NativeRelationLevel(RelationLevel.BONDED),
                            NativePlayerMetrics(1000, 100, 100, 100),
                            1300,
                        ),
                        specialRelations = mapOf(
                            sunJianDead to SpecialRelationType.SPOUSE,
                            player to SpecialRelationType.SPOUSE,
                        ),
                    ),
                )
            }
            ingestion.ingest(
                BridgeSendEventsRequest(
                    campaignKey = key,
                    events = listOf(DayTickEvent(day2, tick2Heroes)),
                    sessionEpoch = 1L,
                    batchSequence = 2L,
                ),
            )

            assertEquals(2, db.specialRelationDao().countByOwnerAndRole(key.value, wuGuotai.value, SpecialRelationType.SPOUSE))
            val wuRowsDay2 = db.specialRelationDao().findByOwner(key.value, wuGuotai.value)
            val endedBeloved = wuRowsDay2.single { it.role == SpecialRelationType.BELOVED }
            assertEquals(SpecialRelationStatus.ENDED, endedBeloved.status)
            assertEquals(SpecialRelationEndReason.SUPERSEDED, endedBeloved.endReason)
            assertEquals(day2.gameDay, endedBeloved.endedDay)
            val activeSpouse = wuRowsDay2.single { it.partnerId == player.value && it.role == SpecialRelationType.SPOUSE }
            assertEquals(SpecialRelationStatus.ACTIVE, activeSpouse.status)

            // Rewind back to day 5 (between day1 and day2):
            // - new SPOUSE started on day 10 is soft-reverted (is_reverted = 1)
            // - BELOVED superseded on day 10 is reopened back to ACTIVE (end_reason = NULL, ended_day = NULL)
            // - historical dead SPOUSE (day 1) stays ENDED / PARTNER_DIED!
            val dayRewind = GameDate(195, 1, 5)
            session.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = CampaignRef(player, ScenarioId("S10202"), "Lu Su", 172),
                    currentDate = dayRewind,
                    playerHero = HeroRef(player, "Lu Su"),
                    sessionEpoch = 2L,
                ),
            )
            assertEquals(1, db.specialRelationDao().countByOwnerAndRole(key.value, wuGuotai.value, SpecialRelationType.SPOUSE))
            val wuRowsAfterRewind = db.specialRelationDao().findByOwner(key.value, wuGuotai.value)
            assertEquals(2, wuRowsAfterRewind.size)
            val reopenedBeloved = wuRowsAfterRewind.single { it.partnerId == player.value }
            assertEquals(SpecialRelationType.BELOVED, reopenedBeloved.role)
            assertEquals(SpecialRelationStatus.ACTIVE, reopenedBeloved.status)
            assertNull(reopenedBeloved.endReason)
            assertNull(reopenedBeloved.endedDay)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun pendingBondCommandAndUnavailableMapNeverEndActiveSpecialRelations() {
        val existing = listOf(
            io.github.hvtklab.heroai.server.infra.database.entity.SpecialRelationEntity(
                id = 10L,
                campaignKey = "c1",
                ownerId = wuGuotai.value,
                partnerId = player.value,
                role = SpecialRelationType.BELOVED,
                status = SpecialRelationStatus.ACTIVE,
                startedDay = 100,
            ),
        )

        // 1. Unavailable (null) specialRelations map must never end the active row.
        val unavailableDiff = SpecialRelationReconciler.reconcile(
            campaignKey = "c1",
            playerHeroId = player,
            gameDay = 105,
            heroes = listOf(
                HeroSnapshot(player, "Lu Su"),
                HeroSnapshot(wuGuotai, "Wu Guotai", nativeSocial = NativeSocialSnapshot(specialRelations = null)),
            ),
            existingRows = existing,
        )
        assertTrue(unavailableDiff.isEmpty)

        // 2. Empty complete map while pair is in pendingBondPairs must NOT end the active row.
        val guardedDiff = SpecialRelationReconciler.reconcile(
            campaignKey = "c1",
            playerHeroId = player,
            gameDay = 105,
            heroes = listOf(
                HeroSnapshot(player, "Lu Su", nativeSocial = NativeSocialSnapshot(specialRelations = emptyMap())),
                HeroSnapshot(wuGuotai, "Wu Guotai", nativeSocial = NativeSocialSnapshot(specialRelations = emptyMap())),
            ),
            existingRows = existing,
            pendingBondPairs = setOf(HeroPair.of(player, wuGuotai)),
        )
        assertTrue(guardedDiff.isEmpty)

        // 3. Once command is acked (pendingBondPairs empty) and complete native map omits it, row ends as DIVORCED.
        val divorcedDiff = SpecialRelationReconciler.reconcile(
            campaignKey = "c1",
            playerHeroId = player,
            gameDay = 106,
            heroes = listOf(
                HeroSnapshot(player, "Lu Su", nativeSocial = NativeSocialSnapshot(specialRelations = emptyMap())),
                HeroSnapshot(wuGuotai, "Wu Guotai", nativeSocial = NativeSocialSnapshot(specialRelations = emptyMap())),
            ),
            existingRows = existing,
        )
        val ending = divorcedDiff.endings.single()
        assertEquals(10L, ending.id)
        assertEquals(SpecialRelationEndReason.DIVORCED, ending.endReason)
        assertEquals(106, ending.endedDay)
    }

    @Test
    fun planSimulationBondSupersedesPreviousRoleInBothDirections() {
        val pair = HeroPair.of(player, wuGuotai)
        val existing = listOf(
            io.github.hvtklab.heroai.server.infra.database.entity.SpecialRelationEntity(
                id = 1L, campaignKey = "c1", ownerId = pair.heroA.value, partnerId = pair.heroB.value,
                role = SpecialRelationType.BELOVED, startedDay = 100,
            ),
            io.github.hvtklab.heroai.server.infra.database.entity.SpecialRelationEntity(
                id = 2L, campaignKey = "c1", ownerId = pair.heroB.value, partnerId = pair.heroA.value,
                role = SpecialRelationType.BELOVED, startedDay = 100,
            ),
        )
        val diff = SpecialRelationReconciler.planSimulationBond("c1", pair, BondType.SPOUSE, 120, existing)
        assertEquals(setOf(1L, 2L), diff.endings.mapTo(hashSetOf()) { it.id })
        assertTrue(diff.endings.all { it.endReason == SpecialRelationEndReason.SUPERSEDED })
        assertEquals(2, diff.inserts.size)
        assertTrue(diff.inserts.all { it.role == SpecialRelationType.SPOUSE })
    }
}
