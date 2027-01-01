package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.ClanId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeClanSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeHouseholdSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.EvidenceCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSource
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Shared pure-Kotlin rewind & latest-coverage reference oracle (`#81`, D20/F9).
 * Moved from production `EvidenceDiff.kt` to `src/test` so Family, Organization, and Bond DAOs
 * are verified against identical timeline semantics after every capture, transition, and rewind.
 */
internal object EvidenceTimelineOracle {
    fun <T> latestCoverageByKey(
        rows: List<T>,
        cutoffDay: Int,
        isReverted: (T) -> Boolean,
        observedDay: (T) -> Int,
        id: (T) -> Long,
        key: (T) -> Any,
    ): Map<Any, T> {
        val best = linkedMapOf<Any, T>()
        for (row in rows) {
            if (isReverted(row) || observedDay(row) > cutoffDay) continue
            val k = key(row)
            val prev = best[k]
            if (prev == null ||
                observedDay(row) > observedDay(prev) ||
                (observedDay(row) == observedDay(prev) && id(row) > id(prev))
            ) {
                best[k] = row
            }
        }
        return best
    }

    fun isEdgeActiveAt(
        isReverted: Boolean,
        observedDay: Int,
        endedDay: Int?,
        cutoffDay: Int,
    ): Boolean = !isReverted && observedDay <= cutoffDay && (endedDay == null || endedDay > cutoffDay)
}

/**
 * F9.1 & F9.2: Verifies Family, Organization, and Bond DAOs match [EvidenceTimelineOracle] across
 * never-read -> PRESENT -> UNAVAILABLE -> PRESENT -> EMPTY, 100 identical ticks, same-day changes,
 * rewind across close day, campaign isolation, unknown Family codes, and Household scoping.
 */
class EvidenceTimelineInvariantTest {
    private val owner = HeroId("h_a")
    private val target = HeroId("h_b")
    private val clanId = ClanId("clan_1")
    private val otherCampaign = "c_other"

    @Test
    fun f9_1_allThreeDomainsMatchReferenceOracleAcrossTransitionsAndReplays() = runTest {
        val dir = Files.createTempDirectory("evidence-oracle-f9-1").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val c1 = "c1"
            val d = { day: Int -> GameDate(195, 1 + (day / 30), 1 + (day % 30)) }

            fun tick(
                day: Int,
                family: NativeFamilySnapshot?,
                clans: Map<ClanId, NativeClanSnapshot>?,
                household: NativeHouseholdSnapshot?,
                bonds: NativeBondSnapshot?,
            ) = DayTickEvent(
                date = d(day),
                heroes = listOf(
                    HeroSnapshot(
                        heroId = owner,
                        name = "A",
                        nativeSocial = NativeSocialSnapshot(liveFamily = family, bonds = bonds),
                    ),
                ),
                liveClans = clans,
                playerHousehold = household,
            )

            // Day 1: Never read -> UNAVAILABLE (must stay silent).
            val t1 = tick(1, null, null, null, null)
            db.familyEvidenceDao().recordFamilyEvidence(c1, t1)
            db.organizationEvidenceDao().recordOrganizationEvidence(c1, owner.value, t1)
            db.bondEvidenceDao().recordBondEvidence(c1, t1)
            assertTrue(db.familyEvidenceDao().findCoverageHistoryByOwner(c1, owner.value).isEmpty())
            assertTrue(db.organizationEvidenceDao().findCoverageHistoryByOrganization(c1, clanId.value).isEmpty())
            assertTrue(db.organizationEvidenceDao().findCoverageHistoryByOrganization(c1, playerHouseholdOrgId(owner.value)).isEmpty())
            assertTrue(db.bondEvidenceDao().findCoverageHistoryByOwner(c1, owner.value).isEmpty())

            // Day 2: PRESENT.
            val presentFamily = NativeFamilySnapshot(fathers = setOf(target), unknownRoleCodes = mapOf(target to 99))
            val presentClans = mapOf(clanId to NativeClanSnapshot(headHeroId = owner, memberHeroIds = setOf(owner)))
            val presentHousehold = NativeHouseholdSnapshot(principalHeroId = owner, retainerHeroIds = setOf(target))
            val presentBonds = NativeBondSnapshot(sworn = setOf(target))

            val t2 = tick(2, presentFamily, presentClans, presentHousehold, presentBonds)
            db.familyEvidenceDao().recordFamilyEvidence(c1, t2)
            db.organizationEvidenceDao().recordOrganizationEvidence(c1, owner.value, t2)
            db.bondEvidenceDao().recordBondEvidence(c1, t2)

            // Day 3: UNAVAILABLE (must preserve active edges, record UNAVAILABLE transition).
            val t3 = tick(3, null, null, null, null)
            db.familyEvidenceDao().recordFamilyEvidence(c1, t3)
            db.organizationEvidenceDao().recordOrganizationEvidence(c1, owner.value, t3)
            db.bondEvidenceDao().recordBondEvidence(c1, t3)

            // Day 4: PRESENT again.
            val t4 = tick(4, presentFamily, presentClans, presentHousehold, presentBonds)
            db.familyEvidenceDao().recordFamilyEvidence(c1, t4)
            db.organizationEvidenceDao().recordOrganizationEvidence(c1, owner.value, t4)
            db.bondEvidenceDao().recordBondEvidence(c1, t4)

            // 100 identical ticks must not duplicate edges or coverage.
            val famEdgesBefore = db.familyEvidenceDao().findEdgeHistoryByOwner(c1, owner.value).size
            val famCovBefore = db.familyEvidenceDao().findCoverageHistoryByOwner(c1, owner.value).size
            val orgEdgesBefore = db.organizationEvidenceDao().findActiveEdgesByCampaign(c1).size
            val orgCovBefore = db.organizationEvidenceDao().findCoverageHistoryByOrganization(c1, clanId.value).size +
                db.organizationEvidenceDao().findCoverageHistoryByOrganization(c1, playerHouseholdOrgId(owner.value)).size
            val bondEdgesBefore = db.bondEvidenceDao().findEdgeHistoryByOwner(c1, owner.value).size
            val bondCovBefore = db.bondEvidenceDao().findCoverageHistoryByOwner(c1, owner.value).size

            for (day in 5..104) {
                val rep = tick(day, presentFamily, presentClans, presentHousehold, presentBonds)
                db.familyEvidenceDao().recordFamilyEvidence(c1, rep)
                db.organizationEvidenceDao().recordOrganizationEvidence(c1, owner.value, rep)
                db.bondEvidenceDao().recordBondEvidence(c1, rep)
            }
            assertEquals(famEdgesBefore, db.familyEvidenceDao().findEdgeHistoryByOwner(c1, owner.value).size)
            assertEquals(famCovBefore, db.familyEvidenceDao().findCoverageHistoryByOwner(c1, owner.value).size)
            assertEquals(orgEdgesBefore, db.organizationEvidenceDao().findActiveEdgesByCampaign(c1).size)
            assertEquals(
                orgCovBefore,
                db.organizationEvidenceDao().findCoverageHistoryByOrganization(c1, clanId.value).size +
                    db.organizationEvidenceDao().findCoverageHistoryByOrganization(c1, playerHouseholdOrgId(owner.value)).size,
            )
            assertEquals(bondEdgesBefore, db.bondEvidenceDao().findEdgeHistoryByOwner(c1, owner.value).size)
            assertEquals(bondCovBefore, db.bondEvidenceDao().findCoverageHistoryByOwner(c1, owner.value).size)

            // Day 105: EMPTY (closes edges).
            val t105 = tick(
                day = 105,
                family = NativeFamilySnapshot(fathers = emptySet(), unknownRoleCodes = emptyMap()),
                clans = emptyMap(),
                household = NativeHouseholdSnapshot(principalHeroId = owner, retainerHeroIds = emptySet()),
                bonds = NativeBondSnapshot(sworn = emptySet()),
            )
            db.familyEvidenceDao().recordFamilyEvidence(c1, t105)
            db.organizationEvidenceDao().recordOrganizationEvidence(c1, owner.value, t105)
            db.bondEvidenceDao().recordBondEvidence(c1, t105)

            // Verify every DAO snapshot matches EvidenceTimelineOracle at cutoffs 2, 3, 4, and 105.
            val allFamEdges = db.familyEvidenceDao().findEdgeHistoryByOwner(c1, owner.value)
            val allFamCov = db.familyEvidenceDao().findCoverageHistoryByOwner(c1, owner.value)
            val allOrgEdges = db.organizationEvidenceDao().findEdgeHistoryByHero(c1, owner.value) +
                db.organizationEvidenceDao().findEdgeHistoryByHero(c1, target.value)
            val allOrgCov = db.organizationEvidenceDao().findCoverageHistoryByOrganization(c1, clanId.value) +
                db.organizationEvidenceDao().findCoverageHistoryByOrganization(c1, playerHouseholdOrgId(owner.value))
            val allBondEdges = db.bondEvidenceDao().findEdgeHistoryByOwner(c1, owner.value)
            val allBondCov = db.bondEvidenceDao().findCoverageHistoryByOwner(c1, owner.value)

            for (dayNum in listOf(2, 3, 4, 105)) {
                val cutoff = d(dayNum).gameDay
                val expectedFamEdges = allFamEdges.filter {
                    EvidenceTimelineOracle.isEdgeActiveAt(it.isReverted, it.observedDay, it.endedDay, cutoff)
                }.map { it.id }.toSet()
                val actualFamEdges = db.familyEvidenceDao().findEdgesAt(c1, cutoff).map { it.id }.toSet()
                assertEquals(expectedFamEdges, actualFamEdges, "family edges mismatch at day=$dayNum")

                val expectedFamCov = EvidenceTimelineOracle.latestCoverageByKey(
                    allFamCov, cutoff, { it.isReverted }, { it.observedDay }, { it.id },
                    { Triple(it.ownerId, it.source, it.slot) },
                ).values.map { it.id }.toSet()
                val actualFamCov = db.familyEvidenceDao().findLatestCoverageAt(c1, cutoff).map { it.id }.toSet()
                assertEquals(expectedFamCov, actualFamCov, "family coverage mismatch at day=$dayNum")

                val expectedOrgEdges = allOrgEdges.filter {
                    EvidenceTimelineOracle.isEdgeActiveAt(it.isReverted, it.observedDay, it.endedDay, cutoff)
                }.map { it.id }.toSet()
                val actualOrgEdges = db.organizationEvidenceDao().findEdgesAt(c1, cutoff).map { it.id }.toSet()
                assertEquals(expectedOrgEdges, actualOrgEdges, "org edges mismatch at day=$dayNum")

                val expectedOrgCov = EvidenceTimelineOracle.latestCoverageByKey(
                    allOrgCov, cutoff, { it.isReverted }, { it.observedDay }, { it.id },
                    { Triple(it.organizationScope to it.organizationId, it.source, it.slot) },
                ).values.map { it.id }.toSet()
                val actualOrgCov = db.organizationEvidenceDao().findLatestCoverageAt(c1, cutoff).map { it.id }.toSet()
                assertEquals(expectedOrgCov, actualOrgCov, "org coverage mismatch at day=$dayNum")

                val expectedBondEdges = allBondEdges.filter {
                    EvidenceTimelineOracle.isEdgeActiveAt(it.isReverted, it.observedDay, it.endedDay, cutoff)
                }.map { it.id }.toSet()
                val actualBondEdges = db.bondEvidenceDao().findEdgesAt(c1, cutoff).map { it.id }.toSet()
                assertEquals(expectedBondEdges, actualBondEdges, "bond edges mismatch at day=$dayNum")

                val expectedBondCov = EvidenceTimelineOracle.latestCoverageByKey(
                    allBondCov, cutoff, { it.isReverted }, { it.observedDay }, { it.id },
                    { Triple(it.ownerId, it.source, it.slot) },
                ).values.map { it.id }.toSet()
                val actualBondCov = db.bondEvidenceDao().findLatestCoverageAt(c1, cutoff).map { it.id }.toSet()
                assertEquals(expectedBondCov, actualBondCov, "bond coverage mismatch at day=$dayNum")
            }

            // Confirm Family unknown codes and Household scope survived cleanly at day 4.
            val day4Cutoff = d(4).gameDay
            val famAt4 = db.familyEvidenceDao().snapshotAt(c1, day4Cutoff)
            assertTrue(famAt4.edges.any { it.unknownCode == 99 })
            assertEquals(
                EvidenceCoverageStatus.PRESENT,
                famAt4.coverage.first { it.slot == FamilyEvidenceSlot.FATHERS && it.source == FamilyEvidenceSource.LIVE }.status,
            )
            val orgAt4 = db.organizationEvidenceDao().snapshotAt(c1, day4Cutoff)
            assertEquals(
                EvidenceCoverageStatus.PRESENT,
                orgAt4.coverage.first { it.slot == OrganizationEvidenceSlot.HOUSEHOLD_RETAINERS && it.source == OrganizationEvidenceSource.LIVE }.status,
            )
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun f9_2_sameDayTieBreakRewindAcrossCloseAndCampaignIsolation() = runTest {
        val dir = Files.createTempDirectory("evidence-oracle-f9-2").toFile()
        val db = openHeroAiDatabase(dir.resolve("memory.db").absolutePath)
        try {
            val c1 = "c1"
            val d = { day: Int -> GameDate(195, 1, day) }
            // Seed another campaign with identical hero IDs.
            val otherTick = DayTickEvent(
                date = d(5),
                heroes = listOf(
                    HeroSnapshot(
                        owner, "A",
                        nativeSocial = NativeSocialSnapshot(
                            bonds = NativeBondSnapshot(sworn = setOf(target)),
                            liveFamily = NativeFamilySnapshot(fathers = setOf(target)),
                        ),
                    ),
                ),
            )
            db.bondEvidenceDao().recordBondEvidence(otherCampaign, otherTick)
            db.familyEvidenceDao().recordFamilyEvidence(otherCampaign, otherTick)

            // Same-day transitions on c1: PRESENT then EMPTY on day 10.
            val present = DayTickEvent(
                date = d(10),
                heroes = listOf(
                    HeroSnapshot(
                        owner, "A",
                        nativeSocial = NativeSocialSnapshot(
                            bonds = NativeBondSnapshot(sworn = setOf(target)),
                            liveFamily = NativeFamilySnapshot(fathers = setOf(target)),
                        ),
                    ),
                ),
            )
            val empty = DayTickEvent(
                date = d(10),
                heroes = listOf(
                    HeroSnapshot(
                        owner, "A",
                        nativeSocial = NativeSocialSnapshot(
                            bonds = NativeBondSnapshot(sworn = emptySet()),
                            liveFamily = NativeFamilySnapshot(fathers = emptySet()),
                        ),
                    ),
                ),
            )
            db.bondEvidenceDao().recordBondEvidence(c1, present)
            db.bondEvidenceDao().recordBondEvidence(c1, empty)
            val bondCov = db.bondEvidenceDao().findLatestCoverageAt(c1, d(10).gameDay)
            assertEquals(
                EvidenceCoverageStatus.EMPTY,
                bondCov.single { it.slot == BondEvidenceSlot.SWORN && it.source == BondEvidenceSource.LIVE }.status,
            )

            // Open on day 10, close on day 15, rewind to day 12 -> edge reopened, other campaign untouched.
            db.bondEvidenceDao().markRevertedAfter(c1, 0)
            db.bondEvidenceDao().recordBondEvidence(c1, present)
            db.bondEvidenceDao().recordBondEvidence(c1, empty.copy(date = d(15)))
            assertTrue(db.bondEvidenceDao().findEdgesAt(c1, d(15).gameDay).isEmpty())

            db.bondEvidenceDao().markRevertedAfter(c1, d(12).gameDay)
            assertEquals(1, db.bondEvidenceDao().findEdgesAt(c1, d(12).gameDay).size)
            assertEquals(1, db.bondEvidenceDao().findEdgesAt(otherCampaign, d(5).gameDay).size)
            assertEquals(1, db.familyEvidenceDao().findEdgesAt(otherCampaign, d(5).gameDay).size)
            // Recapture on day 13 after rewind matches active edge without duplicating.
            db.bondEvidenceDao().recordBondEvidence(c1, present.copy(date = d(13)))
            assertEquals(1, db.bondEvidenceDao().findEdgesAt(c1, d(13).gameDay).size)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }
}
