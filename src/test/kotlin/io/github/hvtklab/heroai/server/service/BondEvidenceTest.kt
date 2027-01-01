package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceType
import io.github.hvtklab.heroai.server.domain.social.model.EvidenceCoverageStatus
import io.github.hvtklab.heroai.server.infra.database.entity.BondEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Covers directed bond evidence recording and availability transitions E01–E08 (`#81`).
 */
class BondEvidenceTest {
    private val owner = HeroId("h_owner")
    private val sworn = HeroId("h_sworn")
    private val spouse = HeroId("h_spouse")
    private val camp = "camp-e"

    private fun tick(day: Int, bonds: NativeBondSnapshot?, family: NativeFamilySnapshot? = null) =
        DayTickEvent(
            date = GameDate(0, 4, day),
            heroes = listOf(
                HeroSnapshot(
                    heroId = owner,
                    name = "Owner",
                    nativeSocial = NativeSocialSnapshot(bonds = bonds, liveFamily = family),
                ),
            ),
        )

    @Test
    fun e01_to_e08_partialSlotsNoInitialSpamTransitionsReplaySameDayRewindAndIsolation() = runTest {
        val dir = Files.createTempDirectory("bond-evidence-test").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val bondDao = db.bondEvidenceDao()
            val familyDao = db.familyEvidenceDao()

            // E02: Initial UNAVAILABLE (null bonds) writes zero coverage and zero edges.
            bondDao.recordBondEvidence(camp, tick(1, bonds = null))
            assertTrue(bondDao.findEdgeHistoryByOwner(camp, owner.value).isEmpty())
            assertTrue(bondDao.findCoverageHistoryByOwner(camp, owner.value).isEmpty())

            // E01: Partial read — SWORN present, ROMANCE null (no prior so no UNAVAILABLE spam), SPOUSE empty.
            bondDao.recordBondEvidence(
                camp,
                tick(2, NativeBondSnapshot(sworn = setOf(sworn), romance = null, spouse = emptySet())),
            )
            val d2Edges = bondDao.findActiveEdgesByCampaign(camp)
            assertEquals(1, d2Edges.size)
            assertEquals(BondEvidenceSlot.SWORN, d2Edges.single().slot)
            assertEquals(sworn.value, d2Edges.single().targetId)
            val d2Cov = bondDao.findCoverageHistoryByOwner(camp, owner.value).associate { it.slot to it.status }
            assertEquals(
                mapOf(
                    BondEvidenceSlot.SWORN to EvidenceCoverageStatus.PRESENT,
                    BondEvidenceSlot.SPOUSE to EvidenceCoverageStatus.EMPTY,
                ),
                d2Cov,
            )

            // E03: PRESENT -> UNAVAILABLE -> PRESENT keeps edge open without ending or duplicating.
            bondDao.recordBondEvidence(
                camp,
                tick(3, NativeBondSnapshot(sworn = null, romance = null, spouse = setOf(spouse))),
            )
            bondDao.recordBondEvidence(
                camp,
                tick(4, NativeBondSnapshot(sworn = setOf(sworn), romance = null, spouse = setOf(spouse))),
            )
            val swornEdges = bondDao.findEdgeHistoryByOwner(camp, owner.value).filter { it.slot == BondEvidenceSlot.SWORN }
            assertEquals(1, swornEdges.size)
            assertNull(swornEdges.single().endedDay)
            val swornCov = bondDao.findCoverageHistoryByOwner(camp, owner.value).filter { it.slot == BondEvidenceSlot.SWORN }
            assertEquals(
                listOf(EvidenceCoverageStatus.PRESENT, EvidenceCoverageStatus.UNAVAILABLE, EvidenceCoverageStatus.PRESENT),
                swornCov.map { it.status },
            )

            // E05: Replay + 100 identical ticks write zero extra rows.
            val edgeCountBefore = bondDao.findEdgeHistoryByOwner(camp, owner.value).size
            val covCountBefore = bondDao.findCoverageHistoryByOwner(camp, owner.value).size
            repeat(100) {
                bondDao.recordBondEvidence(
                    camp,
                    tick(4, NativeBondSnapshot(sworn = setOf(sworn), romance = null, spouse = setOf(spouse))),
                )
            }
            assertEquals(edgeCountBefore, bondDao.findEdgeHistoryByOwner(camp, owner.value).size)
            assertEquals(covCountBefore, bondDao.findCoverageHistoryByOwner(camp, owner.value).size)

            // E04: PRESENT -> EMPTY ends active SWORN edge.
            bondDao.recordBondEvidence(
                camp,
                tick(5, NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = setOf(spouse))),
            )
            val endedSworn = bondDao.findEdgeHistoryByOwner(camp, owner.value).single { it.slot == BondEvidenceSlot.SWORN }
            assertEquals(GameDate(0, 4, 5).gameDay, endedSworn.endedDay)

            // E06: Same-day multiple coverage rows select latest by (observedDay DESC, id DESC).
            val day5 = GameDate(0, 4, 5).gameDay
            bondDao.insertCoverage(
                listOf(
                    BondEvidenceCoverageEntity(
                        campaignKey = camp, ownerId = owner.value,
                        source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.ROMANCE,
                        status = EvidenceCoverageStatus.UNAVAILABLE, observedDay = day5,
                    ),
                ),
            )
            val latestRomance = bondDao.findLatestCoverageAt(camp, day5).single { it.slot == BondEvidenceSlot.ROMANCE }
            assertEquals(EvidenceCoverageStatus.UNAVAILABLE, latestRomance.status)

            // E07: Rewind to day 4 reopens SWORN edge and reverts day 5 coverage.
            bondDao.markRevertedAfter(camp, GameDate(0, 4, 4).gameDay)
            val reopened = bondDao.findActiveEdgesByCampaign(camp).filter { it.slot == BondEvidenceSlot.SWORN }
            assertEquals(1, reopened.size)
            assertEquals(sworn.value, reopened.single().targetId)
            assertTrue(bondDao.findCoverageHistoryByOwner(camp, owner.value).none { it.observedDay > GameDate(0, 4, 4).gameDay })

            // E08: Family evidence stays completely decoupled.
            familyDao.recordFamilyEvidence(
                camp,
                tick(4, bonds = null, family = NativeFamilySnapshot(fathers = setOf(spouse))),
            )
            assertEquals(1, familyDao.findActiveEdgesByOwner(camp, owner.value).size)
            assertTrue(bondDao.findActiveEdgesByCampaign(camp).none { it.bondType == BondEvidenceType.BELOVED })
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }
}
