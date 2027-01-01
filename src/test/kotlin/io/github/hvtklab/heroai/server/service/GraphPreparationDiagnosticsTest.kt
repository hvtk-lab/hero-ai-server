package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CaoTestData
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.logging.GraphPreparationCounts
import io.github.hvtklab.heroai.server.logging.GraphPreparationDiagnostics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield

class GraphPreparationDiagnosticsTest {
    @Test
    fun actualPreparationsCountRepeatedSnapshotsAndStayLocalToEachScope() = runTest {
        val first = GraphPreparationCounts()
        val second = GraphPreparationCounts()
        assertEquals(0, first.total)
        val a = async {
            GraphPreparationDiagnostics.measure(first) {
                val family = PreparedFamilyEvidence.prepare("campaign", 7, emptyList(), sessionEpoch = 1)
                family.explain("a", "b")
                family.explain("b", "a")
                assertEquals(1, first.total)
                yield()
                PreparedFamilyEvidence.prepare("campaign", 7, emptyList(), sessionEpoch = 1)
                PreparedFamilyEvidence.prepare(
                    "campaign", 7, emptyList(), scenarioProfile = CaoTestData.verifiedCaoProfile(), sessionEpoch = 1,
                )
            }
        }
        val b = async {
            GraphPreparationDiagnostics.measure(second) {
                PreparedFamilyEvidence.prepare("campaign", 7, emptyList(), sessionEpoch = 1)
            }
        }
        a.await()
        b.await()
        assertEquals(listOf(2, 1), first.perSnapshot)
        assertEquals(listOf(1), second.perSnapshot)
    }
}
