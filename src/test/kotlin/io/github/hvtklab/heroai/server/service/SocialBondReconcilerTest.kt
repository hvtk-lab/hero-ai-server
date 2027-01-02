package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.session.ContractProtocol
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerMetrics
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerRelationship
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationLevel
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Covers canonical episode lifecycle invariants C01–C06 and policy rules B03–B07 (`#81`).
 */
class SocialBondReconcilerTest {
    private val player = HeroId("WJ10028")
    private val wuGuotai = HeroId("WJ10039")
    private val sunJianDead = HeroId("WJ10038")
    private val other = HeroId("WJ20001")

    @Test
    fun c02_c04_tracksLifecycleDeadSpouseAndRewindWithoutResurrection() = runTest {
        val dir = Files.createTempDirectory("social-bonds-c02-c04").toFile()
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
                bondEvidenceDao = db.bondEvidenceDao(),
                socialBondDao = db.socialBondDao(),
            )
            val ingestion = GameEventProcessor(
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
                bondEvidenceDao = db.bondEvidenceDao(),
                socialBondDao = db.socialBondDao(),
            )

            val day100 = GameDate(195, 1, 1)
            val day150 = GameDate(195, 2, 20)
            val day120 = GameDate(195, 1, 21)
            val key = session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("S10202"), "Lu Su", 172),
                    currentDate = day100,
                    playerHero = HeroRef(player, "Lu Su"),
                    sessionEpoch = 1L,
                ),
            ).campaignKey

            val tick1 = DayTickEvent(
                date = day100,
                heroes = listOf(
                    HeroSnapshot(player, "Lu Su", nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(emptySet(), emptyMap(), emptySet()))),
                    HeroSnapshot(
                        wuGuotai, "Wu Guotai",
                        nativeSocial = NativeSocialSnapshot(
                            playerRelationship = NativePlayerRelationship(
                                NativeRelationStage(RelationStage.GIRLFRIEND),
                                NativeRelationLevel(RelationLevel.BONDED),
                                NativePlayerMetrics(900, 100, 100, 100),
                                1200,
                            ),
                            bonds = NativeBondSnapshot(
                                sworn = emptySet(),
                                romance = mapOf(player to BondType.BELOVED),
                                spouse = setOf(sunJianDead),
                            ),
                        ),
                    ),
                ),
                deceasedHeroIds = setOf(sunJianDead),
            )
            ingestion.process(BridgeSendEventsRequest(campaignKey = key, events = listOf(tick1), sessionEpoch = 1L, batchSequence = 1L))

            val pairPlayerWu = HeroPair.of(player, wuGuotai)
            val pairDeadWu = HeroPair.of(sunJianDead, wuGuotai)
            val after100 = db.socialBondDao().findAllByCampaign(key.value)
            val deadRow = after100.single { it.heroAId == pairDeadWu.heroA.value && it.heroBId == pairDeadWu.heroB.value }
            assertEquals(BondType.SPOUSE, deadRow.bondType)
            assertEquals(SocialBondStatus.ENDED, deadRow.status)
            assertEquals(SocialBondEndReason.PARTNER_DIED, deadRow.endReason)
            val belovedRow = after100.single { it.heroAId == pairPlayerWu.heroA.value && it.heroBId == pairPlayerWu.heroB.value }
            assertEquals(BondType.BELOVED, belovedRow.bondType)
            assertEquals(SocialBondStatus.ACTIVE, belovedRow.status)

            // Day 150: upgrade to SPOUSE; dead spouse stays singular ENDED/PARTNER_DIED.
            val tick2 = tick1.copy(
                date = day150,
                heroes = tick1.heroes.map { h ->
                    if (h.heroId != wuGuotai) h
                    else h.copy(
                        nativeSocial = h.nativeSocial?.copy(
                            playerRelationship = NativePlayerRelationship(
                                NativeRelationStage(RelationStage.COUPLE),
                                NativeRelationLevel(RelationLevel.BONDED),
                                NativePlayerMetrics(1000, 100, 100, 100),
                                1300,
                            ),
                            bonds = NativeBondSnapshot(
                                sworn = emptySet(),
                                romance = emptyMap(),
                                spouse = setOf(sunJianDead, player),
                            ),
                        ),
                    )
                },
            )
            ingestion.process(BridgeSendEventsRequest(campaignKey = key, events = listOf(tick2), sessionEpoch = 1L, batchSequence = 2L))
            // Repeat delivery must not duplicate PARTNER_DIED or SPOUSE.
            ingestion.process(BridgeSendEventsRequest(campaignKey = key, events = listOf(tick2), sessionEpoch = 1L, batchSequence = 2L))

            assertEquals(0, db.socialBondDao().countDuplicateActivePairs(key.value))
            val after150 = db.socialBondDao().findByPair(key.value, pairPlayerWu.heroA.value, pairPlayerWu.heroB.value)
            assertEquals(2, after150.size)
            assertEquals(SocialBondEndReason.SUPERSEDED, after150.single { it.bondType == BondType.BELOVED }.endReason)
            assertEquals(SocialBondStatus.ACTIVE, after150.single { it.bondType == BondType.SPOUSE }.status)
            assertEquals(1, db.socialBondDao().findByPair(key.value, pairDeadWu.heroA.value, pairDeadWu.heroB.value).size)

            // Rewind to day 120: SPOUSE reverted, BELOVED reopened ACTIVE, dead SPOUSE stays ENDED.
            session.syncSession(
                BridgeSyncSessionRequest(
                    schemaVersion = ContractProtocol.VERSION,
                    campaign = CampaignRef(player, ScenarioId("S10202"), "Lu Su", 172),
                    currentDate = day120,
                    playerHero = HeroRef(player, "Lu Su"),
                    sessionEpoch = 2L,
                ),
            )
            val afterRewind = db.socialBondDao().findByPair(key.value, pairPlayerWu.heroA.value, pairPlayerWu.heroB.value)
            assertEquals(1, afterRewind.size)
            assertEquals(BondType.BELOVED, afterRewind.single().bondType)
            assertEquals(SocialBondStatus.ACTIVE, afterRewind.single().status)
            assertNull(afterRewind.single().endReason)
            assertNull(afterRewind.single().endedDay)
            assertEquals(SocialBondStatus.ENDED, db.socialBondDao().findByPair(key.value, pairDeadWu.heroA.value, pairDeadWu.heroB.value).single().status)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun c01_c05_competingClaimsResolveByPriorityDeterministicallyWithoutDivorce() {
        val pair = HeroPair.of(player, wuGuotai)
        val a = HeroSnapshot(player, "A", nativeSocial = NativeSocialSnapshot(
            bonds = NativeBondSnapshot(sworn = setOf(wuGuotai), romance = mapOf(wuGuotai to BondType.BELOVED)),
        ))
        val b = HeroSnapshot(wuGuotai, "B", nativeSocial = NativeSocialSnapshot(
            bonds = NativeBondSnapshot(romance = mapOf(player to BondType.LOVER), spouse = setOf(player)),
        ))
        val permutations = listOf(
            listOf(a, b),
            listOf(b, a),
        )
        for (perm in permutations) {
            val diff = SocialBondReconciler.reconcile(
                campaignKey = "c1",
                playerHeroId = player,
                gameDay = 100,
                heroes = perm,
                existingEpisodes = emptyList(),
            )
            val created = diff.inserts.single()
            assertEquals(pair.heroA.value, created.heroAId)
            assertEquals(pair.heroB.value, created.heroBId)
            assertEquals(BondType.SPOUSE, created.bondType)
            assertEquals(SocialBondStatus.ACTIVE, created.status)
            assertEquals(
                listOf(BondClaimConflict(pair, setOf(BondType.SWORN_BOND, BondType.BELOVED, BondType.LOVER, BondType.SPOUSE), BondType.SPOUSE)),
                diff.conflicts,
                "Competing bond claims must record typed conflict (B04/B05)",
            )
            assertTrue(diff.memories.none { it.content.templateKey.startsWith("journal.bond_ended") })
        }

        // B05: BELOVED beats SWORN_BOND deterministically.
        val diffBeloved = SocialBondReconciler.reconcile(
            campaignKey = "c1",
            playerHeroId = player,
            gameDay = 100,
            heroes = listOf(a, b.copy(nativeSocial = null)),
            existingEpisodes = emptyList(),
        )
        assertEquals(BondType.BELOVED, diffBeloved.inserts.single().bondType)
        assertEquals(
            listOf(BondClaimConflict(pair, setOf(BondType.SWORN_BOND, BondType.BELOVED), BondType.BELOVED)),
            diffBeloved.conflicts,
        )
    }

    @Test
    fun c03_b06_b07_oneSidedAbsenceNeverEndsWhileBilateralEmptyEndsOnceAndPendingProtects() {
        val pair = HeroPair.of(wuGuotai, other)
        val existing = listOf(
            SocialBondEntity(
                id = 10L, campaignKey = "c1",
                heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                bondType = BondType.SWORN_BOND, status = SocialBondStatus.ACTIVE,
                source = SocialBondSource.NATIVE, startedDay = 50,
            ),
        )
        val emptySworn = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = emptySet()))
        val wu = HeroSnapshot(wuGuotai, "Wu", nativeSocial = emptySworn)
        val otherHero = HeroSnapshot(other, "Other")
        val oneSidedDiff = SocialBondReconciler.reconcile(
            campaignKey = "c1", playerHeroId = player, gameDay = 100,
            heroes = listOf(wu, otherHero), existingEpisodes = existing,
        )
        assertTrue(oneSidedDiff.isEmpty)

        // C03: Missing from roster with deceasedHeroIds = null/empty must NOT mark PARTNER_DIED.
        val missingPartnerDiff = SocialBondReconciler.reconcile(
            campaignKey = "c1", playerHeroId = player, gameDay = 100,
            heroes = listOf(wu), existingEpisodes = existing, deceasedHeroIds = emptySet(),
        )
        assertTrue(missingPartnerDiff.isEmpty)

        // Pending bond command protects against ending even on bilateral EMPTY.
        val bilateralEmpty = listOf(wu, otherHero.copy(nativeSocial = emptySworn))
        val guarded = SocialBondReconciler.reconcile(
            campaignKey = "c1", playerHeroId = player, gameDay = 105,
            heroes = bilateralEmpty, existingEpisodes = existing, pendingBondPairs = setOf(pair),
        )
        assertTrue(guarded.isEmpty)

        // B07: Bilateral confirmed EMPTY without pending command ends episode once.
        val endedDiff = SocialBondReconciler.reconcile(
            campaignKey = "c1", playerHeroId = player, gameDay = 106,
            heroes = bilateralEmpty, existingEpisodes = existing,
        )
        val ending = endedDiff.endings.single()
        assertEquals(10L, ending.id)
        assertEquals(SocialBondEndReason.DIVORCED, ending.endReason)
        assertEquals(106, ending.endedDay)
    }

    @Test
    fun c06_unverifiedLegacyEpisodeNeverPromotesInPlaceAndRewindRestoresUnverified() = runTest {
        val dir = Files.createTempDirectory("social-bonds-c06").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val pair = HeroPair.of(player, wuGuotai)
            val legacyId = db.socialBondDao().insert(
                SocialBondEntity(
                    campaignKey = "c1", heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                    bondType = BondType.BELOVED, status = SocialBondStatus.UNVERIFIED,
                    source = SocialBondSource.LEGACY, startedDay = 50,
                ),
            )
            // Confirming BELOVED on day 120 ends UNVERIFIED episode and inserts new ACTIVE NATIVE episode.
            val confirmed = NativeSocialSnapshot(
                bonds = NativeBondSnapshot(romance = mapOf(player to BondType.BELOVED)),
            )
            val diff = SocialBondReconciler.reconcile(
                campaignKey = "c1", playerHeroId = player, gameDay = 120,
                heroes = listOf(HeroSnapshot(player, "P"), HeroSnapshot(wuGuotai, "W", nativeSocial = confirmed)),
                existingEpisodes = db.socialBondDao().findAllByCampaign("c1"),
            )
            assertEquals(listOf(legacyId), diff.endings.map { it.id })
            assertEquals(SocialBondEndReason.SUPERSEDED, diff.endings.single().endReason)
            db.socialBondDao().markEnded(legacyId, SocialBondEndReason.SUPERSEDED, 120)
            db.socialBondDao().insertAll(diff.inserts)

            val activeAt120 = db.socialBondDao().findActiveByCampaign("c1").single()
            assertEquals(SocialBondSource.NATIVE, activeAt120.source)
            assertEquals(SocialBondStatus.ACTIVE, activeAt120.status)

            // Rewind to day 100: NATIVE reverted, LEGACY restored strictly to UNVERIFIED (never ACTIVE!).
            db.socialBondDao().markRevertedAfter("c1", 100)
            db.socialBondDao().reopenEndedAfter("c1", 100)
            val afterRewind = db.socialBondDao().findAllByCampaign("c1").single()
            assertEquals(legacyId, afterRewind.id)
            assertEquals(SocialBondSource.LEGACY, afterRewind.source)
            assertEquals(SocialBondStatus.UNVERIFIED, afterRewind.status)
            assertNull(afterRewind.endReason)
            assertNull(afterRewind.endedDay)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun planSimulationBondSupersedesPreviousActiveEpisode() {
        val pair = HeroPair.of(player, wuGuotai)
        val existing = listOf(
            SocialBondEntity(
                id = 1L, campaignKey = "c1", heroAId = pair.heroA.value, heroBId = pair.heroB.value,
                bondType = BondType.BELOVED, status = SocialBondStatus.ACTIVE,
                source = SocialBondSource.SIMULATION, startedDay = 100,
            ),
        )
        val diff = SocialBondReconciler.planSimulationBond("c1", pair, BondType.SPOUSE, 120, existing)
        assertEquals(listOf(1L), diff.endings.map { it.id })
        assertEquals(SocialBondEndReason.SUPERSEDED, diff.endings.single().endReason)
        assertEquals(BondType.SPOUSE, diff.inserts.single().bondType)
        assertEquals(SocialBondSource.SIMULATION, diff.inserts.single().source)
    }
}
