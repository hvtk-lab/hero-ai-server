package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemorySource
import io.github.hvtklab.heroai.server.domain.memory.ParticipantRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryEntity
import io.github.hvtklab.heroai.server.infra.database.entity.MemoryParticipantEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PendingChoiceEntity
import io.github.hvtklab.heroai.server.infra.database.entity.PendingCommandEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

class CampaignIsolationAndRewindTest {
    @Test
    fun isolatesCampaignsTracksParticipantsAndRewindsFutureMemoriesIncludingFts5() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-server-test").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)

        try {
            val caoRef = CampaignRef(HeroId("hero_caocao"), ScenarioId("scenario_190"), "Cao Cao", 155)
            val liuRef = CampaignRef(HeroId("hero_liubei"), ScenarioId("scenario_190"), "Liu Bei", 161)

            val service = SessionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = RoomTransactionRunner(db),
            )
            val caoSync = service.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = caoRef,
                    currentDate = GameDate(190, 6, 1),
                    playerHero = HeroRef(HeroId("hero_caocao"), "Cao Cao"),
                ),
            )
            assertNull(caoSync.rewoundFromDay)

            val liuSync = service.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = liuRef,
                    currentDate = GameDate(190, 6, 1),
                    playerHero = HeroRef(HeroId("hero_liubei"), "Liu Bei"),
                ),
            )

            val memoryDao = db.memoryDao()
            val pastDate = GameDate(190, 3, 10)
            val futureDate = GameDate(190, 6, 1)

            val pastId = memoryDao.insert(
                MemoryEntity(
                    campaignKey = caoSync.campaignKey.value,
                    gameDay = pastDate.gameDay,
                    source = MemorySource.GAME_NATIVE,
                    category = MemoryCategory.SOCIAL,
                    cityId = "city_chenliu",
                    content = "Drank wine with Xiahou Dun at Chenliu tavern",
                ),
            )
            memoryDao.insertParticipants(
                listOf(
                    MemoryParticipantEntity(pastId, "hero_caocao", ParticipantRole.PRIMARY),
                    MemoryParticipantEntity(pastId, "hero_xiahou", ParticipantRole.PARTICIPANT),
                ),
            )

            val futureId = memoryDao.insert(
                MemoryEntity(
                    campaignKey = caoSync.campaignKey.value,
                    gameDay = futureDate.gameDay,
                    source = MemorySource.LLM_GENERATED,
                    category = MemoryCategory.POLITICS,
                    cityId = "city_chenliu",
                    content = "Xun Yu advised securing Chenliu granaries",
                ),
            )
            memoryDao.insertParticipants(
                listOf(
                    MemoryParticipantEntity(futureId, "hero_xunyu", ParticipantRole.PRIMARY),
                    MemoryParticipantEntity(futureId, "hero_caocao", ParticipantRole.PARTICIPANT),
                ),
            )

            val liuId = memoryDao.insert(
                MemoryEntity(
                    campaignKey = liuSync.campaignKey.value,
                    gameDay = futureDate.gameDay,
                    source = MemorySource.MOD_SIMULATION,
                    category = MemoryCategory.MILESTONE,
                    cityId = "city_chenliu",
                    content = "Sworn brotherhood feast at Chenliu",
                ),
            )
            memoryDao.insertParticipants(
                listOf(
                    MemoryParticipantEntity(liuId, "hero_liubei", ParticipantRole.PRIMARY),
                    MemoryParticipantEntity(liuId, "hero_guanyu", ParticipantRole.PARTICIPANT),
                ),
            )

            // Before rewind: Cao Cao participated in 2 memories
            assertEquals(2, memoryDao.findActiveByHero(caoSync.campaignKey.value, "hero_caocao").size)
            assertEquals(1, memoryDao.findActiveByHero(caoSync.campaignKey.value, "hero_xiahou").size)

            // Rewind Cao Cao to month 4 day 1 -> June 1 memory is soft-reverted, Liu Bei untouched
            val rewindResult = service.syncSession(
                BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                    campaign = caoRef,
                    currentDate = GameDate(190, 4, 1),
                    playerHero = HeroRef(HeroId("hero_caocao"), "Cao Cao"),
                ),
            )
            assertEquals(futureDate.gameDay, rewindResult.rewoundFromDay)

            val caoActive = memoryDao.findActiveByCampaign(caoSync.campaignKey.value)
            assertEquals(1, caoActive.size)
            assertEquals(pastDate.gameDay, caoActive.single().gameDay)
            assertEquals(MemorySource.GAME_NATIVE, caoActive.single().source)
            assertEquals(MemoryCategory.SOCIAL, caoActive.single().category)
            assertEquals(1L, memoryDao.countActiveByCampaign(caoSync.campaignKey.value))
            assertEquals(1, memoryDao.findActiveByHero(caoSync.campaignKey.value, "hero_caocao").size)
            assertEquals(0, memoryDao.findActiveByHero(caoSync.campaignKey.value, "hero_xunyu").size)

            val caoFts = memoryDao.searchActiveFts(caoSync.campaignKey.value, "Chenliu")
            assertEquals(1, caoFts.size)
            assertEquals(pastId, caoFts.single().id)

            val liuActive = memoryDao.findActiveByCampaign(liuSync.campaignKey.value)
            assertEquals(1, liuActive.size)
            assertEquals(liuId, liuActive.single().id)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun rewindRestoresWithdrawnChoiceAndCommandTogetherAndIsolatesSameHeroIdsAcrossCampaigns() = runTest {
        val tempDir = Files.createTempDirectory("hero-ai-68-rewind").toFile()
        val db = openHeroAiDatabase(File(tempDir, "memory.db").absolutePath)
        try {
            val tx = RoomTransactionRunner(db)
            val session = SessionService(
                campaignDao = db.campaignDao(),
                memoryDao = db.memoryDao(),
                relationshipDao = db.relationshipDao(),
                pendingCommandDao = db.pendingCommandDao(),
                transactionRunner = tx,
                pendingChoiceDao = db.pendingChoiceDao(),
                familyEvidenceDao = db.familyEvidenceDao(),
            )
            val camp1 = CampaignRef(HeroId("WJ10001"), ScenarioId("S10102"), "Cao Cao", 155, branchId = "c1")
            val camp2 = CampaignRef(HeroId("WJ10001"), ScenarioId("S10102"), "Cao Cao", 155, branchId = "c2")
            val day100 = GameDate(200, 4, 1)
            val day101 = GameDate(200, 4, 2)
            val k1 = session.syncSession(BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = camp1, currentDate = day100, playerHero = HeroRef(HeroId("WJ10001"), "Cao Cao"))).campaignKey.value
            val k2 = session.syncSession(BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = camp2, currentDate = day100, playerHero = HeroRef(HeroId("WJ10001"), "Cao Cao"))).campaignKey.value

            db.pendingChoiceDao().upsertAll(
                listOf(PendingChoiceEntity(k1, "cmd-100", day100.gameDay, """{"type":"proposal","commandId":"cmd-100","kind":"SWORN","npcId":"WJ10036","npcName":"Cao Ren","effectivePoints":1200,"totalCompat":24}""")),
            )
            db.pendingCommandDao().insertAll(
                listOf(PendingCommandEntity(campaignKey = k1, commandId = "cmd-100", gameDay = day100.gameDay, payloadJson = "{}")),
            )
            db.pendingChoiceDao().upsertAll(
                listOf(PendingChoiceEntity(k2, "cmd-k2", day100.gameDay, """{"type":"proposal","commandId":"cmd-k2","kind":"SWORN","npcId":"WJ10036","npcName":"Cao Ren","effectivePoints":1200,"totalCompat":24}""")),
            )

            // Advance camp1 to day101, withdraw cmd-100, and insert a future dispute edge.
            session.syncSession(BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = camp1, currentDate = day101, playerHero = HeroRef(HeroId("WJ10001"), "Cao Cao")))
            db.familyEvidenceDao().insertEdges(
                listOf(
                    FamilyEvidenceEdgeEntity(
                        campaignKey = k1, ownerId = "WJ10001", targetId = "WJ999",
                        source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS,
                        role = FamilyEdgeRole.FATHER, observedDay = day101.gameDay,
                    ),
                ),
            )
            db.pendingChoiceDao().markResolved(k1, "cmd-100", day101.gameDay)
            db.pendingCommandDao().markAcked(k1, listOf("cmd-100"), day101.gameDay)

            assertEquals(0, db.pendingChoiceDao().findActiveUnresolved(k1).size)
            assertEquals(1, db.pendingChoiceDao().findActiveUnresolved(k2).size)

            // Rewind camp1 to day100 -> choice and command reopen together; future edge reverted; camp2 unchanged.
            session.syncSession(BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, campaign = camp1, currentDate = day100, playerHero = HeroRef(HeroId("WJ10001"), "Cao Cao")))
            assertEquals(listOf("cmd-100"), db.pendingChoiceDao().findActiveUnresolved(k1).map { it.commandId })
            assertEquals(listOf("cmd-100"), db.pendingCommandDao().findUnacked(k1).map { it.commandId })
            assertEquals(0, db.familyEvidenceDao().findActiveEdgesByCampaign(k1).size)
            assertEquals(listOf("cmd-k2"), db.pendingChoiceDao().findActiveUnresolved(k2).map { it.commandId })
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
