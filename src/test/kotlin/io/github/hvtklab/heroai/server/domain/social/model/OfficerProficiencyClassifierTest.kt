package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.bridge.event.HeroStats
import io.github.hvtklab.heroai.contract.common.id.HeroId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OfficerProficiencyClassifierTest {
    @Test
    fun classifiesAllThreeMartialTracksWithTieBreaking() {
        val vanguard = hero(isCivil = false, stats = HeroStats(leadership = 80, valor = 95, will = 70))
        val commander = hero(isCivil = false, stats = HeroStats(leadership = 92, valor = 80, will = 92))
        val defender = hero(isCivil = false, stats = HeroStats(leadership = 80, valor = 70, will = 90))

        assertEquals(OfficerTrack.VANGUARD, OfficerProficiencyClassifier.classify(vanguard).track)
        assertEquals(OfficerTrack.COMMANDER, OfficerProficiencyClassifier.classify(commander).track)
        assertEquals(OfficerTrack.DEFENDER, OfficerProficiencyClassifier.classify(defender).track)
    }

    @Test
    fun classifiesAllThreeCivilTracksWithTieBreaking() {
        val admin = hero(isCivil = true, stats = HeroStats(intelligence = 85, politics = 90, charm = 85))
        val diplomat = hero(isCivil = true, stats = HeroStats(intelligence = 80, politics = 70, charm = 80))
        val strategist = hero(isCivil = true, stats = HeroStats(intelligence = 96, politics = 80, charm = 75))

        assertEquals(OfficerTrack.ADMINISTRATOR, OfficerProficiencyClassifier.classify(admin).track)
        assertEquals(OfficerTrack.DIPLOMAT, OfficerProficiencyClassifier.classify(diplomat).track)
        assertEquals(OfficerTrack.STRATEGIST, OfficerProficiencyClassifier.classify(strategist).track)
    }

    @Test
    fun computesStatTiersAtExactThresholds() {
        val t0 = hero(stats = HeroStats(leadership = 30, valor = 39, will = 30))
        val t1 = hero(stats = HeroStats(leadership = 30, valor = 40, will = 30))
        val t2 = hero(stats = HeroStats(leadership = 30, valor = 55, will = 30))
        val t3 = hero(stats = HeroStats(leadership = 30, valor = 70, will = 30))
        val t4 = hero(stats = HeroStats(leadership = 30, valor = 85, will = 30))

        assertEquals(0, OfficerProficiencyClassifier.classify(t0).tier)
        assertEquals(1, OfficerProficiencyClassifier.classify(t1).tier)
        assertEquals(2, OfficerProficiencyClassifier.classify(t2).tier)
        assertEquals(3, OfficerProficiencyClassifier.classify(t3).tier)
        assertEquals(4, OfficerProficiencyClassifier.classify(t4).tier)
    }

    @Test
    fun computesMeritTiersAndTakesMaxOfStatAndMerit() {
        val lowStatHighMerit = hero(stats = HeroStats(leadership = 30, valor = 35, will = 30), merit = 35_000)
        val justBelowTier1 = hero(stats = HeroStats(leadership = 30, valor = 35, will = 30), merit = 6_999)
        val exactTier1 = hero(stats = HeroStats(leadership = 30, valor = 35, will = 30), merit = 7_000)
        val highStatLowMerit = hero(stats = HeroStats(leadership = 50, valor = 88, will = 50), merit = 1_000)

        assertEquals(5, OfficerProficiencyClassifier.classify(lowStatHighMerit).tier)
        assertEquals(0, OfficerProficiencyClassifier.classify(justBelowTier1).tier)
        assertEquals(1, OfficerProficiencyClassifier.classify(exactTier1).tier)
        assertEquals(4, OfficerProficiencyClassifier.classify(highStatLowMerit).tier)
    }

    @Test
    fun verifiesComplementaryPairsAreSymmetric() {
        assertTrue(OfficerTrack.VANGUARD.isComplementaryTo(OfficerTrack.STRATEGIST))
        assertTrue(OfficerTrack.STRATEGIST.isComplementaryTo(OfficerTrack.VANGUARD))
        assertTrue(OfficerTrack.COMMANDER.isComplementaryTo(OfficerTrack.DIPLOMAT))
        assertTrue(OfficerTrack.DEFENDER.isComplementaryTo(OfficerTrack.ADMINISTRATOR))
        assertFalse(OfficerTrack.VANGUARD.isComplementaryTo(OfficerTrack.COMMANDER))
    }

    private fun hero(
        isCivil: Boolean = false,
        stats: HeroStats = HeroStats(),
        merit: Int = 0,
    ) = HeroSnapshot(
        heroId = HeroId("hero_test"),
        name = "Test",
        isCivil = isCivil,
        stats = stats,
        merit = merit,
    )
}
