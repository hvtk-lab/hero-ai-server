package io.github.hvtklab.heroai.server.service

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.common.CampaignRef
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ScenarioId
import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroRef
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.SiblingRole
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.FamilyKinshipResolver
import io.github.hvtklab.heroai.server.domain.social.explainKinship
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.model.EvidenceCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceDirection
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.FamilyKinshipKind
import io.github.hvtklab.heroai.server.domain.social.model.FamilyQuarantineReason
import io.github.hvtklab.heroai.server.domain.social.model.KinshipLineage
import io.github.hvtklab.heroai.server.domain.social.model.ParentalRole
import io.github.hvtklab.heroai.server.domain.social.model.SiblingCertainty
import io.github.hvtklab.heroai.server.infra.database.HeroAiDatabase
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.dao.FamilyEvidenceDao
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class FamilyEvidenceTest {
    private val child = HeroId("child-A")
    private val father = HeroId("parent-B")
    private val sibling = HeroId("sibling-C")
    private val other = HeroId("other-D")
    private val start = GameDate(0, 4, 7)

    private fun replay(): BridgeSendEventsRequest {
        val json = checkNotNull(javaClass.getResource("/family-replay.json")).readText()
        val siblingFixture = File("../hero-ai-contract/fixtures/v1/family-replay.json")
        if (siblingFixture.exists()) assertEquals(siblingFixture.readLines(), json.lines().dropLastWhile { it.isEmpty() })
        return ContractJson.decodeFromString(json)
    }

    @Test
    fun partialReadRetryReloadAndRewind() = databaseTest { path ->
        val batch = replay()
        val key = withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, start)
            val request = batch.copy(campaignKey = key)
            val accepted = services.ingestion.process(request)
            // Repeat delivery is idempotent across both edges and coverage.
            assertEquals(accepted, services.ingestion.process(request))

            val dao = db.familyEvidenceDao()

            // Live father coverage transitioned: Day 100 PRESENT -> Day 101 UNAVAILABLE -> Day 102 EMPTY.
            val liveFatherCoverage = dao.findCoverageHistoryByOwner(key.value, child.value)
                .filter { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS }
            assertEquals(
                listOf(
                    100 to EvidenceCoverageStatus.PRESENT,
                    101 to EvidenceCoverageStatus.UNAVAILABLE,
                    102 to EvidenceCoverageStatus.EMPTY,
                ),
                liveFatherCoverage.map { it.observedDay to it.status },
            )

            // Scenario father stays active and distinct from the ended live father observation.
            val childHistory = dao.findEdgeHistoryByOwner(key.value, child.value)
            val scenarioFather = childHistory.single {
                it.source == FamilyEvidenceSource.SCENARIO && it.slot == FamilyEvidenceSlot.FATHERS
            }
            assertEquals(father.value, scenarioFather.targetId)
            assertEquals(FamilyEdgeRole.FATHER, scenarioFather.role)
            assertEquals(100, scenarioFather.observedDay)
            assertNull(scenarioFather.endedDay)

            val liveFather = childHistory.single {
                it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS
            }
            assertEquals(father.value, liveFather.targetId)
            assertEquals(100, liveFather.observedDay)
            assertEquals(102, liveFather.endedDay)

            // Mothers slot was confirmed EMPTY on Day 100 and stayed unchanged.
            val liveMothersCoverage = dao.findCoverageHistoryByOwner(key.value, child.value)
                .filter { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.MOTHERS }
            assertEquals(listOf(100 to EvidenceCoverageStatus.EMPTY), liveMothersCoverage.map { it.observedDay to it.status })

            // Sibling and unknown role code preserved distinctly on active edges.
            val activeChildEdges = dao.findActiveEdgesByOwner(key.value, child.value)
            val siblingEdge = activeChildEdges.single { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.SIBLINGS }
            assertEquals(sibling.value, siblingEdge.targetId)
            assertEquals(FamilyEdgeRole.SIBLING, siblingEdge.role)
            assertNull(siblingEdge.unknownCode)

            val unknownEdge = activeChildEdges.single {
                it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.UNKNOWN_ROLE_CODES
            }
            assertEquals(other.value, unknownEdge.targetId)
            assertEquals(FamilyEdgeRole.UNKNOWN, unknownEdge.role)
            assertEquals(0, unknownEdge.unknownCode)

            // Reverse query by targetId enables multi-generation traversal without mirroring on write.
            val incomingToFather = dao.findActiveEdgesByTarget(key.value, father.value)
            assertEquals(listOf(child.value), incomingToFather.map { it.ownerId })
            assertEquals(FamilyEvidenceSource.SCENARIO, incomingToFather.single().source)

            // Father's own live children observation is directional (owner=parent-B -> target=child-A) with no scenario row.
            val fatherEdges = dao.findActiveEdgesByOwner(key.value, father.value)
            assertEquals(1, fatherEdges.size)
            assertEquals(child.value, fatherEdges.single().targetId)
            assertEquals(FamilyEdgeRole.CHILD, fatherEdges.single().role)
            assertEquals(FamilyEvidenceSource.LIVE, fatherEdges.single().source)
            assertTrue(
                dao.findCoverageHistoryByOwner(key.value, father.value)
                    .none { it.source == FamilyEvidenceSource.SCENARIO },
            )

            // Family evidence never writes into social_bonds.
            assertTrue(db.socialBondDao().findByHero(key.value, child.value).isEmpty())
            assertTrue(db.socialBondDao().findByHero(key.value, father.value).isEmpty())
            key
        }

        // Reload, verify campaign isolation, one-sided capture, and rewind reopening ended live father edge.
        withDatabase(path) { db ->
            val services = Services(db)
            val dao = db.familyEvidenceDao()

            // Reload preserves Day 100-102 history intact.
            assertEquals(
                3,
                dao.findCoverageHistoryByOwner(key.value, child.value)
                    .count { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS },
            )

            // Campaign isolation + one-sided observation supplies no reverse observation.
            val otherCampaign = services.sync(2, start, "other")
            val firstTick = batch.events.first() as DayTickEvent
            val oneWay = firstTick.copy(heroes = listOf(firstTick.heroes.first()))
            services.ingestion.process(batch.copy(campaignKey = otherCampaign, sessionEpoch = 2, events = listOf(oneWay)))
            assertTrue(dao.findEdgeHistoryByOwner(otherCampaign.value, father.value).isEmpty())
            assertTrue(dao.findCoverageHistoryByOwner(otherCampaign.value, father.value).isEmpty())

            // Rewind primary campaign to Day 100: reverts Day 101/102 coverage AND reopens the Day 100 live father edge!
            assertEquals(key, services.sync(3, start))
            val rewoundCoverage = dao.findCoverageHistoryByOwner(key.value, child.value)
                .filter { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS }
            assertEquals(listOf(100 to EvidenceCoverageStatus.PRESENT), rewoundCoverage.map { it.observedDay to it.status })
            val reopenedLiveFather = dao.findActiveEdgesByOwner(key.value, child.value)
                .single { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS }
            assertEquals(father.value, reopenedLiveFather.targetId)
            assertNull(reopenedLiveFather.endedDay)
            // Other campaign unaffected by primary rewind.
            assertEquals(1, dao.findActiveEdgesByOwner(otherCampaign.value, child.value).count {
                it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS
            })

            // Re-ingesting full replay restores Day 100-102 cleanly.
            services.ingestion.process(batch.copy(campaignKey = key, sessionEpoch = 3))
            assertEquals(
                listOf(100, 101, 102),
                dao.findCoverageHistoryByOwner(key.value, child.value)
                    .filter { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS }
                    .map { it.observedDay },
            )
        }
    }

    @Test
    fun failedReadCannotRemoveKnownParent() = databaseTest { path ->
        val day1 = GameDate(0, 4, 7)
        val day2 = GameDate(0, 4, 8)
        withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, day1)
            val tick1 = DayTickEvent(
                day1,
                listOf(
                    HeroSnapshot(
                        child, "A",
                        nativeSocial = NativeSocialSnapshot(
                            liveFamily = NativeFamilySnapshot(fathers = setOf(father)),
                        ),
                    ),
                ),
            )
            val tick2Partial = DayTickEvent(
                day2,
                listOf(
                    HeroSnapshot(
                        child, "A",
                        nativeSocial = NativeSocialSnapshot(
                            liveFamily = NativeFamilySnapshot(fathers = null),
                        ),
                    ),
                ),
            )
            services.ingestion.process(replay().copy(campaignKey = key, events = listOf(tick1, tick2Partial)))
            val dao = db.familyEvidenceDao()
            val active = dao.findActiveEdgesByOwner(key.value, child.value)
            assertEquals(1, active.size)
            assertEquals(father.value, active.single().targetId)
            assertNull(active.single().endedDay)
            val coverage = dao.findCoverageHistoryByOwner(key.value, child.value)
                .filter { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS }
            assertEquals(
                listOf(100 to EvidenceCoverageStatus.PRESENT, 101 to EvidenceCoverageStatus.UNAVAILABLE),
                coverage.map { it.observedDay to it.status },
            )
        }
    }

    @Test
    fun legacyUpgradePreservesRolesAndOnlyNewEvidenceChangesHistory() = databaseTest { path ->
        val legacy = HeroSnapshot(
            child, "A",
            nativeSocial = NativeSocialSnapshot(
                bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = emptySet()),
            ),
        )
        val key = withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, start)
            services.ingestion.process(
                replay().copy(campaignKey = key, events = listOf(DayTickEvent(start, listOf(legacy)))),
            )
            assertTrue(db.familyEvidenceDao().findEdgeHistoryByOwner(key.value, child.value).isEmpty())
            assertTrue(db.familyEvidenceDao().findCoverageHistoryByOwner(key.value, child.value).isEmpty())
            key
        }
        BundledSQLiteDriver().open(path).use {
            it.execSQL("DROP TABLE family_evidence_edges")
            it.execSQL("DROP TABLE family_evidence_coverage")
            io.github.hvtklab.heroai.server.infra.database.downgradeV13TablesToVersion(it, targetVersion = 9)
            it.execSQL("PRAGMA user_version = 9")
        }
        withDatabase(path) { db ->
            val services = Services(db)
            assertEquals(key, services.sync(2, start))
            assertTrue(db.familyEvidenceDao().findEdgeHistoryByOwner(key.value, child.value).isEmpty())

            val ids = setOf(father, HeroId("another"))
            fun report(parents: Set<HeroId>) = legacy.copy(
                nativeSocial = NativeSocialSnapshot(
                    liveFamily = NativeFamilySnapshot(fathers = parents, children = setOf(father)),
                ),
            )
            val reports = listOf(report(ids), report(ids.reversed().toSet()), legacy.copy(nativeSocial = null))
            services.ingestion.process(
                replay().copy(
                    campaignKey = key, sessionEpoch = 2,
                    events = reports.map { DayTickEvent(start, listOf(it)) },
                ),
            )
            val dao = db.familyEvidenceDao()
            // Different set orders did not duplicate edges; trailing null recorded UNAVAILABLE without ending edges.
            val activeFathers = dao.findActiveEdgesByOwner(key.value, child.value)
                .filter { it.slot == FamilyEvidenceSlot.FATHERS }
            assertEquals(ids.map { it.value }.toSet(), activeFathers.map { it.targetId }.toSet())
            val activeChildren = dao.findActiveEdgesByOwner(key.value, child.value)
                .filter { it.slot == FamilyEvidenceSlot.CHILDREN }
            assertEquals(listOf(father.value), activeChildren.map { it.targetId })

            val fatherCoverage = dao.findCoverageHistoryByOwner(key.value, child.value)
                .filter { it.source == FamilyEvidenceSource.LIVE && it.slot == FamilyEvidenceSlot.FATHERS }
            assertEquals(
                listOf(EvidenceCoverageStatus.PRESENT, EvidenceCoverageStatus.UNAVAILABLE),
                fatherCoverage.map { it.status },
            )
            assertTrue(db.socialBondDao().findByHero(key.value, child.value).isEmpty())
        }
    }

    @Test
    fun caoPiAndCaoZhiPaternalSiblingFullHalfAndUnresolved() = databaseTest { path ->
        val caoCao = HeroId("cao-cao")
        val caoPi = HeroId("cao-pi")
        val caoZhi = HeroId("cao-zhi")
        val ladyBian = HeroId("lady-bian")
        val ladyZhen = HeroId("lady-zhen")
        val day100 = start
        val day110 = GameDate(0, 4, 17)
        val day120 = GameDate(0, 4, 27)

        withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, day100)
            val dao = db.familyEvidenceDao()

            // Day 100: both name deceased Cao Cao as father only (no direct sibling record, mothers unknown).
            services.ingestion.process(
                replay().copy(
                    campaignKey = key,
                    events = listOf(
                        DayTickEvent(
                            day100,
                            listOf(
                                HeroSnapshot(caoPi, "Cao Pi", nativeSocial = NativeSocialSnapshot(scenarioFamily = NativeFamilySnapshot(fathers = setOf(caoCao)))),
                                HeroSnapshot(caoZhi, "Cao Zhi", nativeSocial = NativeSocialSnapshot(scenarioFamily = NativeFamilySnapshot(fathers = setOf(caoCao)))),
                            ),
                        ),
                    ),
                ),
            )
            val unresolved = dao.explainKinship(key.value, caoPi.value, caoZhi.value, 100)
            assertTrue(unresolved.quarantinedClaims.isEmpty())
            val unresolvedSib = unresolved.supportedPaths.single { it.kind == FamilyKinshipKind.SIBLING }
            assertEquals(KinshipLineage.PATERNAL, unresolvedSib.lineage)
            assertEquals(SiblingCertainty.UNRESOLVED, unresolvedSib.siblingCertainty)
            assertEquals(listOf(100, 100), unresolvedSib.steps.flatMap { it.evidence }.map { it.observedDay })
            assertTrue(unresolvedSib.steps.flatMap { it.evidence }.all { it.effectiveDay == null })

            // Day 110: both share matching maternal ID Lady Bian -> FULL siblings with paternal + maternal paths.
            services.ingestion.process(
                replay().copy(
                    campaignKey = key,
                    batchSequence = 2,
                    events = listOf(
                        DayTickEvent(
                            day110,
                            listOf(
                                HeroSnapshot(caoPi, "Cao Pi", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(mothers = setOf(ladyBian)))),
                                HeroSnapshot(caoZhi, "Cao Zhi", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(mothers = setOf(ladyBian)))),
                            ),
                        ),
                    ),
                ),
            )
            val full = dao.explainKinship(key.value, caoPi.value, caoZhi.value, 110)
            val fullSibPaths = full.supportedPaths.filter { it.kind == FamilyKinshipKind.SIBLING }
            assertEquals(2, fullSibPaths.size)
            assertEquals(setOf(KinshipLineage.PATERNAL, KinshipLineage.MATERNAL), fullSibPaths.map { it.lineage }.toSet())
            assertTrue(fullSibPaths.all { it.siblingCertainty == SiblingCertainty.FULL })

            // Day 120: distinct established mother for Cao Zhi -> HALF siblings, paternal path only.
            services.ingestion.process(
                replay().copy(
                    campaignKey = key,
                    batchSequence = 3,
                    events = listOf(
                        DayTickEvent(
                            day120,
                            listOf(
                                HeroSnapshot(caoZhi, "Cao Zhi", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(mothers = setOf(ladyZhen)))),
                            ),
                        ),
                    ),
                ),
            )
            val half = dao.explainKinship(key.value, caoPi.value, caoZhi.value, 120)
            val halfSib = half.supportedPaths.single { it.kind == FamilyKinshipKind.SIBLING }
            assertEquals(KinshipLineage.PATERNAL, halfSib.lineage)
            assertEquals(SiblingCertainty.HALF, halfSib.siblingCertainty)

            // Earlier cutoff still shows unresolved on day 100 and full on day 110.
            assertEquals(SiblingCertainty.UNRESOLVED, dao.explainKinship(key.value, caoPi.value, caoZhi.value, 100).supportedPaths.single().siblingCertainty)
            assertEquals(SiblingCertainty.FULL, dao.explainKinship(key.value, caoPi.value, caoZhi.value, 110).supportedPaths.first().siblingCertainty)
        }
    }

    @Test
    fun sunFamilyDualFirstCousinUncleNieceAndMaternalControl() = databaseTest { path ->
        val sunJian = HeroId("sun-jian")
        val ladyWu = HeroId("lady-wu")
        val sunCe = HeroId("sun-ce")
        val sunQuan = HeroId("sun-quan")
        val sunCeDaughter = HeroId("sun-ce-daughter")
        val sunDeng = HeroId("sun-deng")

        // Maternal-only control lineage.
        val matGrandmother = HeroId("mat-gm")
        val sisterA = HeroId("sister-a")
        val sisterB = HeroId("sister-b")
        val childOfA = HeroId("child-of-a")
        val childOfB = HeroId("child-of-b")

        withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, start)
            val dao = db.familyEvidenceDao()

            services.ingestion.process(
                replay().copy(
                    campaignKey = key,
                    events = listOf(
                        DayTickEvent(
                            start,
                            listOf(
                                HeroSnapshot(sunCe, "Sun Ce", nativeSocial = NativeSocialSnapshot(scenarioFamily = NativeFamilySnapshot(fathers = setOf(sunJian), mothers = setOf(ladyWu)))),
                                HeroSnapshot(sunQuan, "Sun Quan", nativeSocial = NativeSocialSnapshot(scenarioFamily = NativeFamilySnapshot(fathers = setOf(sunJian), mothers = setOf(ladyWu)))),
                                HeroSnapshot(sunCeDaughter, "Sun Ce Daughter", nativeSocial = NativeSocialSnapshot(scenarioFamily = NativeFamilySnapshot(fathers = setOf(sunCe)))),
                                HeroSnapshot(sunDeng, "Sun Deng", nativeSocial = NativeSocialSnapshot(scenarioFamily = NativeFamilySnapshot(fathers = setOf(sunQuan)))),
                                // Maternal-only control
                                HeroSnapshot(sisterA, "Sister A", nativeSocial = NativeSocialSnapshot(scenarioFamily = NativeFamilySnapshot(mothers = setOf(matGrandmother)))),
                                HeroSnapshot(sisterB, "Sister B", nativeSocial = NativeSocialSnapshot(scenarioFamily = NativeFamilySnapshot(mothers = setOf(matGrandmother)))),
                                HeroSnapshot(childOfA, "Child A", nativeSocial = NativeSocialSnapshot(scenarioFamily = NativeFamilySnapshot(mothers = setOf(sisterA)))),
                                HeroSnapshot(childOfB, "Child B", nativeSocial = NativeSocialSnapshot(scenarioFamily = NativeFamilySnapshot(mothers = setOf(sisterB)))),
                            ),
                        ),
                    ),
                ),
            )

            // Dual first-cousin paths through Sun Jian and Lady Wu.
            val cousins = dao.explainKinship(key.value, sunCeDaughter.value, sunDeng.value, 100)
            assertTrue(cousins.quarantinedClaims.isEmpty())
            val cousinPaths = cousins.supportedPaths.filter { it.kind == FamilyKinshipKind.FIRST_COUSIN }
            assertEquals(2, cousinPaths.size)
            val viaGrandparents = cousinPaths.map { it.steps[1].toHeroId }.toSet()
            assertEquals(setOf(sunJian.value, ladyWu.value), viaGrandparents)
            assertTrue(cousinPaths.all { it.siblingCertainty == SiblingCertainty.FULL })

            // Parent-sibling and sibling-child paths in both directions.
            val uncle = dao.explainKinship(key.value, sunCeDaughter.value, sunQuan.value, 100)
            assertEquals(2, uncle.supportedPaths.count { it.kind == FamilyKinshipKind.PARENT_SIBLING })
            val niece = dao.explainKinship(key.value, sunQuan.value, sunCeDaughter.value, 100)
            assertEquals(2, niece.supportedPaths.count { it.kind == FamilyKinshipKind.SIBLING_CHILD })

            // Grandparent and grandchild in both directions (including paternal grandmother Lady Wu -> Sun Ce -> Daughter).
            assertEquals(
                KinshipLineage.PATERNAL,
                dao.explainKinship(key.value, sunCeDaughter.value, sunJian.value, 100)
                    .supportedPaths.single { it.kind == FamilyKinshipKind.GRANDPARENT }.lineage,
            )
            assertEquals(
                KinshipLineage.PATERNAL,
                dao.explainKinship(key.value, sunJian.value, sunCeDaughter.value, 100)
                    .supportedPaths.single { it.kind == FamilyKinshipKind.GRANDCHILD }.lineage,
            )
            assertEquals(
                KinshipLineage.PATERNAL,
                dao.explainKinship(key.value, sunCeDaughter.value, ladyWu.value, 100)
                    .supportedPaths.single { it.kind == FamilyKinshipKind.GRANDPARENT }.lineage,
            )
            assertEquals(
                KinshipLineage.PATERNAL,
                dao.explainKinship(key.value, ladyWu.value, sunCeDaughter.value, 100)
                    .supportedPaths.single { it.kind == FamilyKinshipKind.GRANDCHILD }.lineage,
            )

            // Maternal-only control preserves MATERNAL lineage and leaves full-vs-half UNRESOLVED.
            val matCousin = dao.explainKinship(key.value, childOfA.value, childOfB.value, 100)
                .supportedPaths.single { it.kind == FamilyKinshipKind.FIRST_COUSIN }
            assertEquals(KinshipLineage.MATERNAL, matCousin.lineage)
            assertEquals(SiblingCertainty.UNRESOLVED, matCousin.siblingCertainty)
            assertEquals(
                KinshipLineage.MATERNAL,
                dao.explainKinship(key.value, childOfA.value, sisterB.value, 100)
                    .supportedPaths.single { it.kind == FamilyKinshipKind.PARENT_SIBLING }.lineage,
            )
            assertEquals(
                KinshipLineage.MATERNAL,
                dao.explainKinship(key.value, sisterB.value, childOfA.value, 100)
                    .supportedPaths.single { it.kind == FamilyKinshipKind.SIBLING_CHILD }.lineage,
            )
        }
    }

    @Test
    fun liuFengConflictFailedReadWithdrawalRewindAndSeparateAdoption() = databaseTest { path ->
        val liuFeng = HeroId("liu-feng")
        val fatherA = HeroId("kou-a")
        val fatherB = HeroId("live-b")
        val cleanMother = HeroId("mother-m")
        val liuBei = HeroId("liu-bei")
        val surnameOnly = HeroId("liu-stranger")
        val day100 = start
        val day110 = GameDate(0, 4, 17)
        val day115 = GameDate(0, 4, 22)
        val day120 = GameDate(0, 4, 27)

        val key = withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, day100)
            val dao = db.familyEvidenceDao()

            // Day 100: scenario names father A and clean mother M; Liu Bei is only in bonds (adoption/sworn).
            val day100Batch = replay().copy(
                campaignKey = key,
                events = listOf(
                    DayTickEvent(
                        day100,
                        listOf(
                            HeroSnapshot(
                                liuFeng, "Liu Feng",
                                nativeSocial = NativeSocialSnapshot(
                                    bonds = NativeBondSnapshot(sworn = setOf(liuBei)),
                                    scenarioFamily = NativeFamilySnapshot(fathers = setOf(fatherA), mothers = setOf(cleanMother)),
                                ),
                            ),
                            HeroSnapshot(surnameOnly, "Liu Stranger"),
                        ),
                    ),
                ),
            )
            services.ingestion.process(day100Batch)
            // Duplicate replay is idempotent.
            services.ingestion.process(day100Batch)

            val at100 = dao.explainKinship(key.value, liuFeng.value, fatherA.value, 100)
            assertEquals(1, at100.supportedPaths.count { it.kind == FamilyKinshipKind.PARENT })
            assertTrue(at100.quarantinedClaims.isEmpty())
            assertEquals(100, at100.supportedPaths.single().steps.single().evidence.single().observedDay)
            assertNull(at100.supportedPaths.single().steps.single().evidence.single().effectiveDay)

            // Adoption/oath and shared surname supply no descent path.
            assertTrue(dao.explainKinship(key.value, liuFeng.value, liuBei.value, 100).supportedPaths.isEmpty())
            assertTrue(dao.explainKinship(key.value, liuFeng.value, surnameOnly.value, 100).supportedPaths.isEmpty())

            // Day 110: live source names B -> quarantine both A and B while clean mother M survives!
            services.ingestion.process(
                replay().copy(
                    campaignKey = key,
                    batchSequence = 2,
                    events = listOf(
                        DayTickEvent(
                            day110,
                            listOf(
                                HeroSnapshot(
                                    liuFeng, "Liu Feng",
                                    nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(fatherB))),
                                ),
                            ),
                        ),
                    ),
                ),
            )
            val at110 = dao.explainKinship(key.value, liuFeng.value, fatherA.value, 110)
            assertTrue(at110.supportedPaths.isEmpty())
            assertEquals(setOf(fatherA.value, fatherB.value), at110.quarantinedClaims.map { it.targetId }.toSet())
            assertTrue(at110.quarantinedClaims.all { FamilyQuarantineReason.CONFLICTING_FATHER in it.reasons })
            val motherAt110 = dao.explainKinship(key.value, liuFeng.value, cleanMother.value, 110)
            assertEquals(ParentalRole.MOTHER, motherAt110.supportedPaths.single().parentalRole)

            // Day 115: failed read (fathers = null) preserves the dispute.
            services.ingestion.process(
                replay().copy(
                    campaignKey = key,
                    batchSequence = 3,
                    events = listOf(
                        DayTickEvent(
                            day115,
                            listOf(
                                HeroSnapshot(
                                    liuFeng, "Liu Feng",
                                    nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = null)),
                                ),
                            ),
                        ),
                    ),
                ),
            )
            val at115 = dao.explainKinship(key.value, liuFeng.value, fatherA.value, 115)
            assertTrue(at115.supportedPaths.isEmpty())
            assertEquals(setOf(fatherA.value, fatherB.value), at115.quarantinedClaims.map { it.targetId }.toSet())
            assertTrue(
                at115.coverage.any {
                    it.ownerId == liuFeng.value && it.source == FamilyEvidenceSource.LIVE &&
                        it.slot == FamilyEvidenceSlot.FATHERS && it.status == EvidenceCoverageStatus.UNAVAILABLE &&
                        it.observedDay == 115
                },
            )

            // Day 120: complete empty live slot withdraws B, leaving A supported again.
            services.ingestion.process(
                replay().copy(
                    campaignKey = key,
                    batchSequence = 4,
                    events = listOf(
                        DayTickEvent(
                            day120,
                            listOf(
                                HeroSnapshot(
                                    liuFeng, "Liu Feng",
                                    nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = emptySet())),
                                ),
                            ),
                        ),
                    ),
                ),
            )
            val at120 = dao.explainKinship(key.value, liuFeng.value, fatherA.value, 120)
            assertEquals(ParentalRole.FATHER, at120.supportedPaths.single().parentalRole)
            assertTrue(at120.quarantinedClaims.isEmpty())

            // Cutoff query at day 110 reveals the dispute without leaking day 120 withdrawal.
            val historical110 = dao.explainKinship(key.value, liuFeng.value, fatherA.value, 110)
            assertTrue(historical110.supportedPaths.isEmpty())
            assertEquals(setOf(fatherA.value, fatherB.value), historical110.quarantinedClaims.map { it.targetId }.toSet())
            // Cutoff query at day 100 reveals nothing about day 110.
            assertEquals(1, dao.explainKinship(key.value, liuFeng.value, fatherA.value, 100).supportedPaths.size)
            assertTrue(dao.explainKinship(key.value, liuFeng.value, fatherA.value, 100).quarantinedClaims.isEmpty())
            key
        }

        // Save/reload, campaign isolation with identical hero IDs, and physical rewind to day 110.
        withDatabase(path) { db ->
            val services = Services(db)
            val dao = db.familyEvidenceDao()

            // Reload retains day 120 state.
            assertEquals(1, dao.explainKinship(key.value, liuFeng.value, fatherA.value, 120).supportedPaths.size)

            // Separate campaign sharing identical hero IDs is completely isolated.
            val otherKey = services.sync(2, day100, "alt-scenario")
            assertTrue(dao.explainKinship(otherKey.value, liuFeng.value, fatherA.value, 120).supportedPaths.isEmpty())
            assertTrue(dao.explainKinship(otherKey.value, liuFeng.value, fatherA.value, 120).quarantinedClaims.isEmpty())

            // Physical rewind of primary campaign to day 110 restores the dispute.
            assertEquals(key, services.sync(3, day110))
            val rewound110 = dao.explainKinship(key.value, liuFeng.value, fatherA.value, 110)
            assertTrue(rewound110.supportedPaths.isEmpty())
            assertEquals(setOf(fatherA.value, fatherB.value), rewound110.quarantinedClaims.map { it.targetId }.toSet())

            // Physical rewind to day 100 restores clean father A.
            assertEquals(key, services.sync(4, day100))
            val rewound100 = dao.explainKinship(key.value, liuFeng.value, fatherA.value, 100)
            assertEquals(1, rewound100.supportedPaths.size)
            assertTrue(rewound100.quarantinedClaims.isEmpty())
        }
    }

    private val campaign = "camp-1"

    private fun edge(
        owner: String,
        target: String,
        role: FamilyEdgeRole,
        source: FamilyEvidenceSource = FamilyEvidenceSource.LIVE,
        slot: FamilyEvidenceSlot = when (role) {
            FamilyEdgeRole.FATHER -> FamilyEvidenceSlot.FATHERS
            FamilyEdgeRole.MOTHER -> FamilyEvidenceSlot.MOTHERS
            FamilyEdgeRole.CHILD -> FamilyEvidenceSlot.CHILDREN
            FamilyEdgeRole.BROTHER, FamilyEdgeRole.SISTER, FamilyEdgeRole.SIBLING -> FamilyEvidenceSlot.SIBLINGS
            FamilyEdgeRole.UNKNOWN -> FamilyEvidenceSlot.UNKNOWN_ROLE_CODES
        },
        day: Int = 100,
        unknownCode: Int? = if (role == FamilyEdgeRole.UNKNOWN) 99 else null,
    ) = FamilyEvidenceEdgeEntity(
        campaignKey = campaign,
        ownerId = owner,
        targetId = target,
        source = source,
        slot = slot,
        role = role,
        unknownCode = unknownCode,
        observedDay = day,
    )

    @Test
    fun disjointEstablishedParentsQuarantineSiblingReportsAndDependentPaths() {
        val edges = listOf(
            edge("a", "f", FamilyEdgeRole.FATHER), edge("a", "m", FamilyEdgeRole.MOTHER),
            edge("b", "g", FamilyEdgeRole.FATHER), edge("n", "b", FamilyEdgeRole.CHILD, day = 110),
            edge("a", "b", FamilyEdgeRole.BROTHER), edge("b", "a", FamilyEdgeRole.SIBLING),
            edge("x", "a", FamilyEdgeRole.MOTHER), edge("y", "b", FamilyEdgeRole.FATHER),
        )
        fun explain(a: String, b: String, day: Int = 110) =
            FamilyKinshipResolver.resolve(campaign, a, b, day, edges)

        assertEquals(FamilyKinshipKind.SIBLING, explain("a", "b", 109).supportedPaths.single().kind)
        val disputed = explain("a", "b")
        assertTrue(disputed.supportedPaths.isEmpty())
        assertEquals(2, disputed.quarantinedClaims.size)
        assertTrue(disputed.quarantinedClaims.all { FamilyQuarantineReason.DISJOINT_SIBLING_PARENTS in it.reasons })
        assertEquals(disputed, FamilyKinshipResolver.resolve(campaign, "a", "b", 110, edges.reversed()))
        assertTrue(explain("x", "b").supportedPaths.isEmpty())
        assertTrue(explain("b", "x").supportedPaths.isEmpty())
        assertTrue(explain("x", "y").supportedPaths.isEmpty())
        assertEquals(FamilyKinshipKind.PARENT, explain("a", "m").supportedPaths.single().kind)
    }

    @Test
    fun classificationKeepsOffPathEvidenceAtTheCutoff() {
        val edges = listOf(
            edge("a", "f", FamilyEdgeRole.FATHER), edge("b", "f", FamilyEdgeRole.FATHER),
            edge("a", "m", FamilyEdgeRole.MOTHER), edge("b", "n", FamilyEdgeRole.MOTHER, day = 110),
            edge("x", "a", FamilyEdgeRole.MOTHER),
        )
        fun path(from: String, day: Int) =
            FamilyKinshipResolver.resolve(campaign, from, "b", day, edges).supportedPaths.single()

        val half = path("a", 110)
        assertEquals(SiblingCertainty.HALF, half.siblingCertainty)
        assertEquals(setOf("m", "n"), half.classificationEvidence.map { it.targetId }.toSet())
        val parentSibling = path("x", 110)
        assertEquals(FamilyKinshipKind.PARENT_SIBLING, parentSibling.kind)
        assertEquals(SiblingCertainty.HALF, parentSibling.siblingCertainty)
        assertEquals(half.classificationEvidence, parentSibling.classificationEvidence)
        val day110Evidence = parentSibling.classificationEvidence.single { it.targetId == "n" }
        assertEquals(110, day110Evidence.observedDay)
        assertNull(day110Evidence.effectiveDay)
        val earlier = path("x", 109)
        assertEquals(FamilyKinshipKind.PARENT_SIBLING, earlier.kind)
        assertEquals(SiblingCertainty.UNRESOLVED, earlier.siblingCertainty)
        assertTrue(earlier.classificationEvidence.isEmpty())
        assertEquals(earlier.steps, parentSibling.steps)
    }

    @Test
    fun explanationUsesOneSnapshotInsteadOfSeparateDaoReads() = databaseTest { path ->
        withDatabase(path) { db ->
            val real = db.familyEvidenceDao()
            real.insertEdges(listOf(edge("a", "f", FamilyEdgeRole.FATHER)))
            val guarded = object : FamilyEvidenceDao by real {
                override suspend fun findEdgesAt(campaignKey: String, day: Int): Nothing =
                    error("Independent edge read can race a rewind")

                override suspend fun findLatestCoverageAt(campaignKey: String, day: Int): Nothing =
                    error("Independent coverage read can race a rewind")
            }
            val result = guarded.explainKinship(campaign, "a", "f", 100)
            assertEquals(FamilyKinshipKind.PARENT, result.supportedPaths.single().kind)
        }
    }

    @Test
    fun reverseChildExplicitSiblingAndQuarantineRulesAreOrderIndependent() = runTest {
        // 1. Reverse CHILD edge leaves parental role UNSPECIFIED; UNKNOWN code creates no path.
        val reverseOnly = listOf(edge("p1", "c1", FamilyEdgeRole.CHILD), edge("p1", "u1", FamilyEdgeRole.UNKNOWN))
        val parentView = FamilyKinshipResolver.resolve(campaign, "c1", "p1", 100, reverseOnly)
        assertEquals(ParentalRole.UNSPECIFIED, parentView.supportedPaths.single().parentalRole)
        assertEquals(FamilyEvidenceDirection.REVERSE, parentView.supportedPaths.single().steps.single().evidence.single().direction)
        val childView = FamilyKinshipResolver.resolve(campaign, "p1", "c1", 100, reverseOnly)
        assertEquals(ParentalRole.UNSPECIFIED, childView.supportedPaths.single().parentalRole)
        assertEquals(FamilyEvidenceDirection.FORWARD, childView.supportedPaths.single().steps.single().evidence.single().direction)
        assertTrue(FamilyKinshipResolver.resolve(campaign, "p1", "u1", 100, reverseOnly).supportedPaths.isEmpty())

        // 2. Explicit sibling link works both ways without inventing sex on reverse endpoint.
        val sibEdges = listOf(edge("s1", "s2", FamilyEdgeRole.BROTHER))
        val s1ToS2 = FamilyKinshipResolver.resolve(campaign, "s1", "s2", 100, sibEdges).supportedPaths.single()
        assertEquals(FamilyEdgeRole.BROTHER, s1ToS2.explicitSiblingRole)
        assertEquals(SiblingCertainty.UNRESOLVED, s1ToS2.siblingCertainty)
        val s2ToS1 = FamilyKinshipResolver.resolve(campaign, "s2", "s1", 100, sibEdges).supportedPaths.single()
        assertEquals(FamilyEdgeRole.SIBLING, s2ToS1.explicitSiblingRole)
        assertEquals(FamilyEvidenceDirection.REVERSE, s2ToS1.steps.single().evidence.single().direction)

        // 2b. Structural PARENT_SIBLING / SIBLING_CHILD resolution preserves explicit sibling roles without guessing sex.
        val kinEdges = listOf(
            edge("k-child", "k-parent", FamilyEdgeRole.FATHER),
            edge("k-parent", "k-uncle", FamilyEdgeRole.BROTHER),
            edge("k-parent", "k-aunt", FamilyEdgeRole.SISTER),
            edge("k-parent", "k-unknown-sib", FamilyEdgeRole.SIBLING),
            edge("k-p2", "k-u2", FamilyEdgeRole.BROTHER),
            edge("k-niece", "k-p2", FamilyEdgeRole.FATHER),
            edge("k-nephew", "k-p2", FamilyEdgeRole.FATHER),
        )
        val unclePath = FamilyKinshipResolver.resolve(campaign, "k-child", "k-uncle", 100, kinEdges).supportedPaths.single()
        assertEquals(FamilyKinshipKind.PARENT_SIBLING, unclePath.kind)
        assertEquals(FamilyEdgeRole.BROTHER, unclePath.explicitSiblingRole)
        val auntPath = FamilyKinshipResolver.resolve(campaign, "k-child", "k-aunt", 100, kinEdges).supportedPaths.single()
        assertEquals(FamilyKinshipKind.PARENT_SIBLING, auntPath.kind)
        assertEquals(FamilyEdgeRole.SISTER, auntPath.explicitSiblingRole)
        val unknownSibPath = FamilyKinshipResolver.resolve(campaign, "k-child", "k-unknown-sib", 100, kinEdges).supportedPaths.single()
        assertEquals(FamilyKinshipKind.PARENT_SIBLING, unknownSibPath.kind)
        assertEquals(FamilyEdgeRole.SIBLING, unknownSibPath.explicitSiblingRole)
        assertEquals(FamilyKinshipKind.SIBLING_CHILD, FamilyKinshipResolver.resolve(campaign, "k-u2", "k-niece", 100, kinEdges).supportedPaths.single().kind)
        assertEquals(FamilyKinshipKind.SIBLING_CHILD, FamilyKinshipResolver.resolve(campaign, "k-u2", "k-nephew", 100, kinEdges).supportedPaths.single().kind)

        // 3. All quarantine rules + order independence + clean maternal survival.
        val impossibleEdges = listOf(
            // Conflicting mothers on mchild with clean father mdad
            edge("mchild", "mom1", FamilyEdgeRole.MOTHER),
            edge("mchild", "mom2", FamilyEdgeRole.MOTHER),
            edge("mchild", "mdad", FamilyEdgeRole.FATHER),
            // Dual parental role (same hero listed as both FATHER and MOTHER)
            edge("dchild", "dual", FamilyEdgeRole.FATHER),
            edge("dchild", "dual", FamilyEdgeRole.MOTHER),
            // > 2 distinct total parents including reverse CHILD edge
            edge("tchild", "tp1", FamilyEdgeRole.FATHER),
            edge("tchild", "tp2", FamilyEdgeRole.MOTHER),
            edge("tp3", "tchild", FamilyEdgeRole.CHILD),
            // Self-parentage
            edge("self", "self", FamilyEdgeRole.FATHER),
            // 3-node cycle cycA -> cycB -> cycC -> cycA plus clean external mother cycMom -> cycA
            edge("cycA", "cycB", FamilyEdgeRole.FATHER),
            edge("cycB", "cycC", FamilyEdgeRole.FATHER),
            edge("cycC", "cycA", FamilyEdgeRole.FATHER),
            edge("cycA", "cycMom", FamilyEdgeRole.MOTHER),
        )
        val forward = FamilyKinshipResolver.resolve(campaign, "cycA", "cycMom", 100, impossibleEdges)
        val reversed = FamilyKinshipResolver.resolve(campaign, "cycA", "cycMom", 100, impossibleEdges.reversed())
        assertEquals(forward, reversed)
        assertEquals(ParentalRole.MOTHER, forward.supportedPaths.single().parentalRole)
        assertEquals(3, forward.quarantinedClaims.count { FamilyQuarantineReason.ANCESTRY_CYCLE in it.reasons })

        // Conflicting mothers: both moms quarantined, clean father survives.
        val mRes = FamilyKinshipResolver.resolve(campaign, "mchild", "mdad", 100, impossibleEdges)
        assertEquals(FamilyKinshipResolver.resolve(campaign, "mchild", "mdad", 100, impossibleEdges.reversed()), mRes)
        assertEquals(ParentalRole.FATHER, mRes.supportedPaths.single().parentalRole)
        assertEquals(2, mRes.quarantinedClaims.count { FamilyQuarantineReason.CONFLICTING_MOTHER in it.reasons })

        // Dual parental role: both claims quarantined.
        val dRes = FamilyKinshipResolver.resolve(campaign, "dchild", "dual", 100, impossibleEdges)
        assertTrue(dRes.supportedPaths.isEmpty())
        assertEquals(2, dRes.quarantinedClaims.count { FamilyQuarantineReason.DUAL_PARENTAL_ROLE in it.reasons })

        // > 2 distinct total parents including reverse CHILD: all 3 quarantined.
        val tRes = FamilyKinshipResolver.resolve(campaign, "tchild", "tp1", 100, impossibleEdges)
        assertTrue(tRes.supportedPaths.isEmpty())
        assertEquals(3, tRes.quarantinedClaims.count { FamilyQuarantineReason.TOO_MANY_PARENTS in it.reasons })

        // Self-parentage: quarantined and no self path.
        val selfRes = FamilyKinshipResolver.resolve(campaign, "self", "self", 100, impossibleEdges)
        assertTrue(selfRes.supportedPaths.isEmpty())
        assertEquals(1, selfRes.quarantinedClaims.count { FamilyQuarantineReason.SELF_PARENTAGE in it.reasons })

        // Unrelated clean family in the same campaign sees no quarantined claims from the others.
        val clean = impossibleEdges + listOf(edge("cleanChild", "cleanMom", FamilyEdgeRole.MOTHER))
        val cleanRes = FamilyKinshipResolver.resolve(campaign, "cleanChild", "cleanMom", 100, clean)
        assertEquals(1, cleanRes.supportedPaths.size)
        assertTrue(cleanRes.quarantinedClaims.isEmpty())
    }

    @Test
    fun upgradedCampaignReproducesSameExplanationAcrossReloadAndReplay() = databaseTest { path ->
        val parent = HeroId("u-parent")
        val childA = HeroId("u-child-a")
        val childB = HeroId("u-child-b")
        val day100 = start
        val key = withDatabase(path) { db ->
            val services = Services(db)
            val key = services.sync(1, day100)
            services.ingestion.process(
                replay().copy(
                    campaignKey = key,
                    events = listOf(
                        DayTickEvent(
                            day100,
                            listOf(
                                HeroSnapshot(
                                    childA, "A",
                                    nativeSocial = NativeSocialSnapshot(
                                        bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = emptySet()),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            )
            key
        }
        BundledSQLiteDriver().open(path).use {
            it.execSQL("DROP TABLE family_evidence_edges")
            it.execSQL("DROP TABLE family_evidence_coverage")
            io.github.hvtklab.heroai.server.infra.database.downgradeV13TablesToVersion(it, targetVersion = 9)
            it.execSQL("PRAGMA user_version = 9")
        }
        val expected = withDatabase(path) { db ->
            val services = Services(db)
            assertEquals(key, services.sync(2, day100))
            val tick = DayTickEvent(
                day100,
                listOf(
                    HeroSnapshot(childA, "A", nativeSocial = NativeSocialSnapshot(scenarioFamily = NativeFamilySnapshot(fathers = setOf(parent)))),
                    HeroSnapshot(childB, "B", nativeSocial = NativeSocialSnapshot(liveFamily = NativeFamilySnapshot(fathers = setOf(parent)))),
                ),
            )
            val batch = replay().copy(campaignKey = key, sessionEpoch = 2, events = listOf(tick))
            services.ingestion.process(batch)
            val first = db.familyEvidenceDao().explainKinship(key.value, childA.value, childB.value, 100)
            assertEquals(SiblingCertainty.UNRESOLVED, first.supportedPaths.single().siblingCertainty)
            assertEquals(KinshipLineage.PATERNAL, first.supportedPaths.single().lineage)
            // Duplicate replay produces identical explanation.
            services.ingestion.process(batch)
            assertEquals(first, db.familyEvidenceDao().explainKinship(key.value, childA.value, childB.value, 100))
            first
        }
        withDatabase(path) { db ->
            assertEquals(expected, db.familyEvidenceDao().explainKinship(key.value, childA.value, childB.value, 100))
        }
    }

    private suspend fun <T> withDatabase(path: String, block: suspend (HeroAiDatabase) -> T): T {
        val db = openHeroAiDatabase(path)
        try {
            return block(db)
        } finally {
            db.close()
        }
    }

    private fun databaseTest(block: suspend (String) -> Unit) = runTest {
        val dir = Files.createTempDirectory("family-evidence").toFile()
        try {
            block(dir.resolve("memory.db").absolutePath)
        } finally {
            dir.deleteRecursively()
        }
    }

    private class Services(db: HeroAiDatabase) {
        private val tx = RoomTransactionRunner(db)
        private val session = SessionService(
            db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(), tx,
            pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
            bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(), nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
        )
        val ingestion = GameEventProcessor(
            db.campaignDao(), db.memoryDao(), db.relationshipDao(), db.pendingCommandDao(),
            BattleBondProcessor(), DailySocialProcessor(), MonthlyDecayProcessor(), tx,
            pendingChoiceDao = db.pendingChoiceDao(), bridgeSessionDao = db.bridgeSessionDao(),
            bondEvidenceDao = db.bondEvidenceDao(), socialBondDao = db.socialBondDao(), nativeOutgoingBaselineDao = db.nativeOutgoingBaselineDao(),
            familyEvidenceDao = db.familyEvidenceDao(),
        )

        suspend fun sync(epoch: Long, day: GameDate, scenario: String = "main") = session.syncSession(
            BridgeSyncSessionRequest(schemaVersion = io.github.hvtklab.heroai.contract.session.ContractProtocol.VERSION, 
                campaign = CampaignRef(HeroId("player"), ScenarioId(scenario), "P", 170),
                currentDate = day, playerHero = HeroRef(HeroId("player"), "P"), sessionEpoch = epoch,
            ),
        ).campaignKey
    }
}
