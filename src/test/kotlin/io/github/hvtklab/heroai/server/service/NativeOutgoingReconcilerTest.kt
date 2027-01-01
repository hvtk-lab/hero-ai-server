package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ProvinceId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.hero.HeroStats
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationLevel
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityCalculator
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.compatibility.PairCompatibility
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.SocialInteractionResolver
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceType
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.domain.social.settings.ConflictLevel
import io.github.hvtklab.heroai.server.infra.database.entity.BondEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.NativeOutgoingBaselineEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativeOutgoingReconcilerTest {
    private val player = HeroId("WJ00001")
    private val sunCe = HeroId("WJ10001")
    private val huangZu = HeroId("WJ10002")
    private val yuanShao = HeroId("WJ10003")
    private val yuanShu = HeroId("WJ10004")
    private val liuBei = HeroId("WJ10005")
    private val guanYu = HeroId("WJ10006")

    @Test
    fun legacySweepAppliesCases22AThrough22E() {
        val pairBloodFeud = HeroPair.of(sunCe, huangZu)
        val pairKinshipFeud = HeroPair.of(yuanShao, yuanShu)
        val pairRealNativeSpouse = HeroPair.of(liuBei, guanYu)

        val heroes = listOf(
            // 2.2B + 2.2C: Sun Ce has BLOOD_FEUD toward Huang Zu and NO native SPOUSE/SWORN bond.
            HeroSnapshot(
                heroId = sunCe,
                name = "Sun Ce",
                nativeSocial = NativeSocialSnapshot(
                    outgoingLevels = mapOf(huangZu to NativeRelationLevel(RelationLevel.BLOOD_FEUD)),
                    bonds = NativeBondSnapshot(emptySet(), emptyMap(), emptySet()),
                ),
            ),
            HeroSnapshot(
                heroId = huangZu,
                name = "Huang Zu",
                nativeSocial = NativeSocialSnapshot(
                    outgoingLevels = emptyMap(),
                    bonds = NativeBondSnapshot(emptySet(), emptyMap(), emptySet()),
                ),
            ),
            // 2.2E: Yuan Shao & Yuan Shu are mutually Antagonistic (-3); kinship lives outside bonds.
            HeroSnapshot(
                heroId = yuanShao,
                name = "Yuan Shao",
                nativeSocial = NativeSocialSnapshot(
                    outgoingLevels = mapOf(yuanShu to NativeRelationLevel(RelationLevel.ANTAGONISTIC)),
                    bonds = NativeBondSnapshot(emptySet(), emptyMap(), emptySet()),
                ),
            ),
            HeroSnapshot(
                heroId = yuanShu,
                name = "Yuan Shu",
                nativeSocial = NativeSocialSnapshot(
                    outgoingLevels = mapOf(yuanShao to NativeRelationLevel(RelationLevel.ANTAGONISTIC)),
                    bonds = NativeBondSnapshot(emptySet(), emptyMap(), emptySet()),
                ),
            ),
            // 2.2A: Established real native SWORN_BOND is preserved even if outgoingLevels had a stale negative entry.
            HeroSnapshot(
                heroId = liuBei,
                name = "Liu Bei",
                nativeSocial = NativeSocialSnapshot(
                    outgoingLevels = mapOf(guanYu to NativeRelationLevel(RelationLevel.GRUDGE)),
                    bonds = NativeBondSnapshot(sworn = setOf(guanYu)),
                ),
            ),
            HeroSnapshot(
                heroId = guanYu,
                name = "Guan Yu",
                nativeSocial = NativeSocialSnapshot(
                    outgoingLevels = emptyMap(),
                    bonds = NativeBondSnapshot(sworn = setOf(liuBei)),
                ),
            ),
        )

        val existing = mapOf(
            // Legacy ghost SWORN_BOND + positive score on a Blood Feud pair (2.2B + 2.2C).
            pairBloodFeud to Relationship(
                pair = pairBloodFeud,
                bond = BondType.SWORN_BOND,
                aToB = DirectionalStance(RelationMetrics(favor = 240), RelationStage.BROTHER),
                bToA = DirectionalStance(RelationMetrics(favor = 240), RelationStage.BROTHER),
            ),
            // Legacy positive score on blood-relative rivals (2.2E).
            pairKinshipFeud to Relationship(
                pair = pairKinshipFeud,
                aToB = DirectionalStance(RelationMetrics(favor = 120), RelationStage.SAME_BLOOD),
                bToA = DirectionalStance(RelationMetrics(favor = 120), RelationStage.SAME_BLOOD),
            ),
            // Real native SWORN_BOND (2.2A).
            pairRealNativeSpouse to Relationship(
                pair = pairRealNativeSpouse,
                bond = BondType.SWORN_BOND,
                aToB = DirectionalStance(RelationMetrics(favor = 1200), RelationStage.BROTHER),
                bToA = DirectionalStance(RelationMetrics(favor = 1200), RelationStage.BROTHER),
            ),
        )

        val diff = NativeOutgoingReconciler.reconcile(
            campaignKey = "camp",
            playerHeroId = player,
            gameDay = 72700,
            heroes = heroes,
            deceasedHeroIds = emptySet(),
            existingRelationships = existing,
            existingBaselines = emptyList(),
        )

        val byPair = diff.updatedRelationships.associateBy { it.pair }
        val fixedBloodFeud = requireNotNull(byPair[pairBloodFeud])
        assertNull(fixedBloodFeud.bond, "2.2B must revoke ghost bond absent from complete native bonds")
        assertEquals(RelationLevel.BLOOD_FEUD, fixedBloodFeud.stanceOf(sunCe).level)
        assertEquals(240, fixedBloodFeud.stanceOf(huangZu).metrics.favor, "Untouched reverse direction stays independent")
        assertEquals(1, diff.revokedGhostBonds)

        val fixedKinship = requireNotNull(byPair[pairKinshipFeud])
        assertNull(fixedKinship.bond)
        assertEquals(RelationStage.NONE, fixedKinship.stanceOf(yuanShao).stage)
        assertEquals(RelationLevel.ANTAGONISTIC, fixedKinship.stanceOf(yuanShao).level)
        assertEquals(RelationLevel.ANTAGONISTIC, fixedKinship.stanceOf(yuanShu).level)

        assertNull(byPair[pairRealNativeSpouse], "2.2A must not mutate established native bond")
        assertEquals(1, diff.keptNativeBonds)
        assertTrue(diff.memories.isEmpty(), "Initial legacy sweep should be silent (no synthetic journal spam)")
    }

    @Test
    fun liveReconcileSyncsBothNativeDropsAndNativeRisesWhileRespectingUnchangedSimulation() {
        val pair = HeroPair.of(sunCe, huangZu)
        val heroes = listOf(
            HeroSnapshot(
                heroId = sunCe,
                name = "Sun Ce",
                cityId = CityId("C1"),
                nativeSocial = NativeSocialSnapshot(
                    outgoingLevels = mapOf(huangZu to NativeRelationLevel(RelationLevel.BLOOD_FEUD)),
                    bonds = NativeBondSnapshot(emptySet(), emptyMap(), emptySet()),
                ),
            ),
            HeroSnapshot(
                heroId = huangZu,
                name = "Huang Zu",
                cityId = CityId("C1"),
                nativeSocial = NativeSocialSnapshot(
                    outgoingLevels = mapOf(sunCe to NativeRelationLevel(RelationLevel.FRIEND)),
                    bonds = NativeBondSnapshot(emptySet(), emptyMap(), emptySet()),
                ),
            ),
        )

        val existing = mapOf(
            pair to Relationship(
                pair = pair,
                aToB = DirectionalStance(RelationMetrics(favor = -200), RelationStage.NONE),
                bToA = DirectionalStance(RelationMetrics(favor = -350), RelationStage.NONE),
            ),
        )
        val baselines = listOf(
            NativeOutgoingBaselineEntity("camp", sunCe.value, huangZu.value, RelationLevel.GRUDGE.tier, 72690),
            NativeOutgoingBaselineEntity("camp", huangZu.value, sunCe.value, RelationLevel.ANTAGONISTIC.tier, 72690),
        )

        val diff = NativeOutgoingReconciler.reconcile(
            campaignKey = "camp",
            playerHeroId = player,
            gameDay = 72700,
            heroes = heroes,
            deceasedHeroIds = emptySet(),
            existingRelationships = existing,
            existingBaselines = baselines,
        )

        val updated = diff.updatedRelationships.single()
        assertEquals(RelationLevel.BLOOD_FEUD, updated.stanceOf(sunCe).level)
        assertEquals(RelationLevel.FRIEND, updated.stanceOf(huangZu).level)
        assertEquals(1, diff.liveDrops)
        assertEquals(1, diff.liveRises)
        assertTrue(diff.memories.any { it.primaryReasonCode == MemoryReasonCode.HOSTILITY_ESCALATED })
        assertTrue(diff.memories.any { it.primaryReasonCode == MemoryReasonCode.HOSTILITY_EASED })

        // Next tick with unchanged native levels respects simulation changes (no overwrite).
        val simulated = updated.withStance(sunCe, DirectionalStance(RelationMetrics(favor = -800), RelationStage.NONE))
        val unchangedDiff = NativeOutgoingReconciler.reconcile(
            campaignKey = "camp",
            playerHeroId = player,
            gameDay = 72701,
            heroes = heroes,
            deceasedHeroIds = emptySet(),
            existingRelationships = mapOf(pair to simulated),
            existingBaselines = diff.updatedBaselines,
        )
        assertTrue(unchangedDiff.isEmpty)
    }

    @Test
    fun explicitDeceasedHeroIdsProtectsPrisonersFromFalsePartnerDied() {
        val spouseId = HeroId("WJ20001")
        val prisonerId = HeroId("WJ20002")
        val deadId = HeroId("WJ20003")
        val heroes = listOf(
            HeroSnapshot(
                heroId = spouseId,
                name = "Lady Wu",
                nativeSocial = NativeSocialSnapshot(
                    bonds = NativeBondSnapshot(spouse = setOf(prisonerId, deadId)),
                ),
            ),
        )
        val existingRows = listOf(
            SocialBondEntity(
                id = 1L,
                campaignKey = "camp",
                heroAId = spouseId.value,
                heroBId = prisonerId.value,
                bondType = BondType.SPOUSE,
                status = SocialBondStatus.ACTIVE,
                source = SocialBondSource.NATIVE,
                startedDay = 72000,
            ),
        )
        val activeEdges = listOf(
            BondEvidenceEdgeEntity(campaignKey = "camp", ownerId = spouseId.value, targetId = prisonerId.value, source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.SPOUSE, bondType = BondEvidenceType.SPOUSE, observedDay = 72700),
            BondEvidenceEdgeEntity(campaignKey = "camp", ownerId = spouseId.value, targetId = deadId.value, source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.SPOUSE, bondType = BondEvidenceType.SPOUSE, observedDay = 72700),
        )

        val diff = SocialBondReconciler.reconcile(
            campaignKey = "camp",
            playerHeroId = player,
            gameDay = 72700,
            heroes = heroes,
            existingEpisodes = existingRows,
            activeBondEdges = activeEdges,
            latestBondCoverage = emptyList(),
            deceasedHeroIds = setOf(deadId),
        )

        assertTrue(diff.endings.none { it.id == 1L }, "Living prisoner absent from heroes must NOT be marked PARTNER_DIED")
        val deadInsert = diff.inserts.single { it.heroAId == spouseId.value && it.heroBId == deadId.value }
        assertEquals(SocialBondStatus.ENDED, deadInsert.status)
        assertEquals(SocialBondEndReason.PARTNER_DIED, deadInsert.endReason)
    }

    @Test
    fun bloodFeudRaisesArgueChanceCapAndContextualJournalTemplatesTrigger() {
        val pair = HeroPair.of(sunCe, huangZu)
        val sunCeSnap = HeroSnapshot(
            heroId = sunCe,
            name = "Sun Ce",
            factionId = FactionId("WU"),
            cityId = CityId("C1"),
            provinceId = ProvinceId("P1"),
            traits = listOf("LikeWine", "Proud"),
            stats = HeroStats(valor = 92),
        )
        val huangZuSnap = HeroSnapshot(
            heroId = huangZu,
            name = "Huang Zu",
            factionId = FactionId("LIUBIAO"),
            cityId = CityId("C1"),
            provinceId = ProvinceId("P1"),
            traits = listOf("LikeWine", "Proud"),
            stats = HeroStats(valor = 72),
        )
        val feudRel = Relationship(
            pair = pair,
            aToB = DirectionalStance(RelationMetrics(favor = -950), RelationStage.NONE),
            bToA = DirectionalStance(RelationMetrics(favor = -950), RelationStage.NONE),
        )

        val processor = DailySocialProcessor(Random(1))
        val feudChance = processor.computeArgueChance(sunCeSnap, huangZuSnap, feudRel, totalCompat = -20)
        assertTrue(feudChance > 50 && feudChance <= 80, "Blood feud argue chance should exceed 50% (was $feudChance)")

        val resolver = SocialInteractionResolver(
            random = object : Random() {
                override fun nextBits(bitCount: Int): Int = 0
                override fun nextInt(until: Int): Int = until - 1
            },
            nextCommandId = { io.github.hvtklab.heroai.contract.common.id.CommandId("cmd-1") },
            conflictLevel = ConflictLevel.NORMAL,
        )
        val friendlyRel = Relationship(pair = pair)
        val harmonyOutcome = resolver.resolve(
            heroA = sunCeSnap,
            heroB = huangZuSnap,
            relationship = friendlyRel,
            compatibility = PairCompatibility(CompatibilityCalculator.evaluate(sunCeSnap, huangZuSnap), DynamicCompatibility()),
            gameDay = 72700,
            playerHeroId = player,
        )
        assertEquals("journal.harmony.drink", harmonyOutcome.memoryContent.templateKey)
    }
}
