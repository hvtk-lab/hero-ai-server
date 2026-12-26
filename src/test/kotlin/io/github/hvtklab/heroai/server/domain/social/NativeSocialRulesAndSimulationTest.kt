package io.github.hvtklab.heroai.server.domain.social

import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ProvinceId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.hero.HeroStats
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativeRelationLevel
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityCalculator
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.compatibility.PairCompatibility
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.SocialInteractionKind
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.SocialInteractionResolver
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MonthlyMajorEventsProcessor
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.model.NativeSocialRules
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.seeding.HistoricalRelationSeeder
import io.github.hvtklab.heroai.server.domain.social.settings.ConflictLevel
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativeSocialRulesAndSimulationTest {
    @Test
    fun traitCapsFollowNativePrecedenceAndFavorCapsScaleWithStageAndBond() {
        val highHero = HeroSnapshot(
            heroId = HeroId("h_high"),
            name = "Generous",
            traits = listOf("Appreciate", "Proud", "Grate", "Indifferent", "Persistent", "Free"),
        )
        // 300 always takes precedence over 100
        val highCaps = NativeSocialRules.traitCaps(highHero)
        assertEquals(300, highCaps.respectCap)
        assertEquals(300, highCaps.gratitudeCap)
        assertEquals(300, highCaps.approvalCap)

        val lowHero = HeroSnapshot(
            heroId = HeroId("h_low"),
            name = "Aloof",
            traits = listOf("Proud", "Indifferent", "Free"),
        )
        val lowCaps = NativeSocialRules.traitCaps(lowHero)
        assertEquals(100, lowCaps.respectCap)
        assertEquals(100, lowCaps.gratitudeCap)
        assertEquals(100, lowCaps.approvalCap)

        val defaultCaps = NativeSocialRules.traitCaps(HeroSnapshot(heroId = HeroId("h_mid"), name = "Balanced"))
        assertEquals(200, defaultCaps.respectCap)
        assertEquals(200, defaultCaps.gratitudeCap)
        assertEquals(200, defaultCaps.approvalCap)

        assertEquals(600, NativeSocialRules.favorCap(RelationLevel.FRIEND, null))
        assertEquals(700, NativeSocialRules.favorCap(RelationLevel.GOOD_FRIEND, null))
        assertEquals(800, NativeSocialRules.favorCap(RelationLevel.BEST_FRIEND, null))
        assertEquals(1200, NativeSocialRules.favorCap(RelationLevel.FRIEND, SpecialRelationType.BELOVED))
        assertEquals(Int.MAX_VALUE, NativeSocialRules.favorCap(RelationLevel.BONDED, SpecialRelationType.SWORN_BOND))
        assertEquals(Int.MAX_VALUE, NativeSocialRules.favorCap(RelationLevel.BONDED, SpecialRelationType.SPOUSE))
    }

    @Test
    fun hysteresisTraitOffsetsOppositeSexAndSincerePromotionBonusMatchNativeRules() {
        val sincereSameSex = HeroSnapshot(
            heroId = HeroId("h_sincere"),
            name = "Lu Su",
            gender = HeroGender.MALE,
            traits = listOf("Sincere", "Appreciate", "Grate", "Free"),
        )
        val peerMale = HeroSnapshot(heroId = HeroId("h_lumeng"), name = "Lu Meng", gender = HeroGender.MALE)
        val peerFemale = HeroSnapshot(heroId = HeroId("h_lady"), name = "Lady Wu", gender = HeroGender.FEMALE)

        // Sincere shifts same-sex Friend entry from >300 to >350; at 350 stays NONE
        val at350 = NativeSocialRules.applyMetricDelta(
            stance = DirectionalStance(RelationMetrics(favor = 340), RelationStage.NONE),
            delta = RelationMetrics(favor = 10),
            owner = sincereSameSex,
            target = peerMale,
            specialRole = null,
        )
        assertEquals(RelationStage.NONE, at350.updated.stage)
        assertFalse(at350.sincereBonusApplied)

        // Crossing 351 promotes to FRIEND and adds +20 Sincere Favor bonus -> 371
        val promoted = NativeSocialRules.applyMetricDelta(
            stance = at350.updated,
            delta = RelationMetrics(favor = 1),
            owner = sincereSameSex,
            target = peerMale,
            specialRole = null,
        )
        assertEquals(RelationStage.FRIEND, promoted.updated.stage)
        assertEquals(RelationStage.FRIEND, promoted.promotedStage)
        assertTrue(promoted.sincereBonusApplied)
        assertEquals(371, promoted.updated.metrics.favor)

        // Hysteresis retains FRIEND at 257 and only demotes below 150
        val retained = NativeSocialRules.applyMetricDelta(
            stance = promoted.updated,
            delta = RelationMetrics(favor = -114),
            owner = sincereSameSex,
            target = peerMale,
            specialRole = null,
        )
        assertEquals(257, retained.updated.total)
        assertEquals(RelationStage.FRIEND, retained.updated.stage)

        val demoted = NativeSocialRules.applyMetricDelta(
            stance = retained.updated,
            delta = RelationMetrics(favor = -120),
            owner = sincereSameSex,
            target = peerMale,
            specialRole = null,
        )
        assertEquals(137, demoted.updated.total)
        assertEquals(RelationStage.NONE, demoted.updated.stage)
        assertEquals(RelationStage.NONE, demoted.demotedStage)

        // Opposite-sex entry requires > 400 (+50 for Sincere = >450)
        val oppBelow = NativeSocialRules.applyMetricDelta(
            stance = DirectionalStance(RelationMetrics(favor = 440), RelationStage.NONE),
            delta = RelationMetrics(favor = 10),
            owner = sincereSameSex,
            target = peerFemale,
            specialRole = null,
        )
        assertEquals(RelationStage.NONE, oppBelow.updated.stage)
        val oppPromoted = NativeSocialRules.applyMetricDelta(
            stance = oppBelow.updated,
            delta = RelationMetrics(favor = 5),
            owner = sincereSameSex,
            target = peerFemale,
            specialRole = null,
        )
        assertEquals(RelationStage.OPPOSITE_SEX_FRIEND, oppPromoted.updated.stage)
    }

    @Test
    fun asymmetricConflictEscalationAndReconciliationEmitEnrichedJournalEntries() {
        var seq = 0
        val proudHero = HeroSnapshot(
            heroId = HeroId("hero_a"),
            name = "Zhang Fei",
            cityId = CityId("city_xu"),
            traits = listOf("Proud", "HotTempered"),
        )
        val calmHero = HeroSnapshot(
            heroId = HeroId("hero_b"),
            name = "Liu Ye",
            cityId = CityId("city_xu"),
            traits = listOf("Calm", "Gentle"),
        )
        val pair = HeroPair.of(proudHero.heroId, calmHero.heroId)
        val starting = Relationship(
            pair = pair,
            aToB = DirectionalStance(RelationMetrics(favor = -35), RelationStage.NONE),
            bToA = DirectionalStance(RelationMetrics(favor = -10), RelationStage.NONE),
        )

        // Force conflict (roll < argueChance)
        val conflictSeed = (0..100).first { Random(it).nextInt(100) < 5 }
        val conflictResolver = SocialInteractionResolver(
            random = Random(conflictSeed),
            nextCommandId = { CommandId("cmd-${++seq}") },
            conflictLevel = ConflictLevel.NORMAL,
        )
        val conflictOutcome = conflictResolver.resolve(
            heroA = proudHero,
            heroB = calmHero,
            relationship = starting,
            compatibility = PairCompatibility(CompatibilityCalculator.evaluate(proudHero, calmHero), DynamicCompatibility()),
            gameDay = 100,
            playerHeroId = null,
        )
        assertEquals(SocialInteractionKind.CONFLICT, conflictOutcome.kind)
        // Proud loses -20 (-35 -> -55 AT_ODDS), Calm loses only -10 (-10 -> -20 UNACQUAINTED)
        assertEquals(-55, conflictOutcome.updated.stanceOf(proudHero.heroId).total)
        assertEquals(RelationLevel.AT_ODDS, conflictOutcome.updated.stanceOf(proudHero.heroId).level)
        assertEquals(-20, conflictOutcome.updated.stanceOf(calmHero.heroId).total)
        assertEquals(RelationLevel.UNACQUAINTED, conflictOutcome.updated.stanceOf(calmHero.heroId).level)
        assertEquals(MemoryReasonCode.HOSTILITY_ESCALATED, conflictOutcome.primaryReasonCode)
        assertEquals("journal.hostility_escalated", conflictOutcome.memoryContent.templateKey)
        assertTrue(conflictOutcome.reasonDetails.any { it.code.value == "STAGE" && it.params["value"] == "AT_ODDS" })
        assertTrue(conflictOutcome.reasonDetails.any { it.code.value == "REVERSE_FAVOR" })

        // Now force harmony -> proud hero rises from -55 back into UNACQUAINTED -> emits reconciliation journal
        val harmonySeed = (0..100).first { Random(it).nextInt(100) >= 50 }
        val harmonyResolver = SocialInteractionResolver(
            random = Random(harmonySeed),
            nextCommandId = { CommandId("cmd-${++seq}") },
            conflictLevel = ConflictLevel.NORMAL,
        )
        val reconcileOutcome = harmonyResolver.resolve(
            heroA = proudHero,
            heroB = calmHero,
            relationship = conflictOutcome.updated,
            compatibility = PairCompatibility(CompatibilityCalculator.evaluate(proudHero, calmHero), DynamicCompatibility()),
            gameDay = 105,
            playerHeroId = null,
        )
        assertEquals(SocialInteractionKind.HARMONY, reconcileOutcome.kind)
        assertEquals(MemoryReasonCode.HOSTILITY_EASED, reconcileOutcome.primaryReasonCode)
        assertEquals("journal.reconciliation", reconcileOutcome.memoryContent.templateKey)
    }

    @Test
    fun defaultSettingsMultiYearSimulationProducesRealisticArchetypeDivergenceAndNoOneSidedBonds() {
        val prov = ProvinceId("prov_jing")
        val city = CityId("city_xiangkou")
        val faction = FactionId("wu")
        val player = HeroSnapshot(
            heroId = HeroId("hero_player"),
            name = "Lu Su",
            factionId = faction,
            provinceId = ProvinceId("prov_other"), // outside NPC province so NPC pairs interact cleanly
            gender = HeroGender.MALE,
            age = 28,
        )

        // Archetype 1: High-compat generous same-sex pair (should gain all 4 metrics & reach GOOD/BEST_FRIEND or SWORN)
        val genA = HeroSnapshot(
            heroId = HeroId("npc_gen_a"),
            name = "Generous A",
            factionId = faction,
            cityId = city,
            provinceId = prov,
            gender = HeroGender.MALE,
            age = 25,
            stats = HeroStats(leadership = 80, valor = 85, charm = 80),
            traits = listOf("LikeFriends", "Appreciate", "Grate", "Persistent", "LikeWine", "Sincere"),
        )
        val genB = HeroSnapshot(
            heroId = HeroId("npc_gen_b"),
            name = "Generous B",
            factionId = faction,
            cityId = city,
            provinceId = prov,
            gender = HeroGender.MALE,
            age = 26,
            stats = HeroStats(leadership = 90, valor = 88, charm = 82),
            traits = listOf("LikeFriends", "Appreciate", "Grate", "Persistent", "LikeWine"),
        )

        // Archetype 2: Aloof low-cap pair (Proud + Indifferent + Free + CautiousFriends -> secondary metrics capped at 100)
        val aloofA = HeroSnapshot(
            heroId = HeroId("npc_aloof_a"),
            name = "Aloof A",
            factionId = faction,
            cityId = city,
            provinceId = ProvinceId("prov_aloof"),
            gender = HeroGender.MALE,
            age = 30,
            stats = HeroStats(leadership = 75, valor = 75),
            traits = listOf("Proud", "Indifferent", "Free", "CautiousFriends"),
        )
        val aloofB = HeroSnapshot(
            heroId = HeroId("npc_aloof_b"),
            name = "Aloof B",
            factionId = faction,
            cityId = city,
            provinceId = ProvinceId("prov_aloof"),
            gender = HeroGender.MALE,
            age = 31,
            stats = HeroStats(leadership = 75, valor = 75),
            traits = listOf("Proud", "Indifferent", "Free", "CautiousFriends"),
        )

        // Archetype 3: Opposite-sex high-compat unmarried pair (should reach romance under default settings)
        val romM = HeroSnapshot(
            heroId = HeroId("npc_rom_m"),
            name = "Suitor M",
            factionId = faction,
            cityId = city,
            provinceId = ProvinceId("prov_rom"),
            gender = HeroGender.MALE,
            age = 24,
            stats = HeroStats(leadership = 82, valor = 86, charm = 88),
            traits = listOf("LikeFriends", "Appreciate", "Grate", "Persistent", "LikeBook"),
        )
        val romF = HeroSnapshot(
            heroId = HeroId("npc_rom_f"),
            name = "Lady F",
            factionId = faction,
            cityId = city,
            provinceId = ProvinceId("prov_rom"),
            gender = HeroGender.FEMALE,
            age = 22,
            stats = HeroStats(leadership = 78, intelligence = 86, charm = 90),
            traits = listOf("LikeFriends", "Appreciate", "Grate", "Persistent", "LikeBook"),
        )

        // Archetype 4: Seeded asymmetric pair (A hates B at BLOOD_FEUD -6, B likes A at BEST_FRIEND +4)
        // Must NEVER form a sworn bond or marriage while A -> B is negative!
        val haterA = HeroSnapshot(
            heroId = HeroId("npc_asym_a"),
            name = "Sun Ce",
            factionId = FactionId("wu_clan"),
            provinceId = ProvinceId("prov_asym"),
            gender = HeroGender.MALE,
            age = 24,
            traits = listOf("Proud", "HotTempered"),
            nativeSocial = NativeSocialSnapshot(
                outgoingLevels = mapOf(HeroId("npc_asym_b") to NativeRelationLevel(RelationLevel.BLOOD_FEUD)),
            ),
        )
        val admirerB = HeroSnapshot(
            heroId = HeroId("npc_asym_b"),
            name = "Huang Zu",
            factionId = FactionId("jing_clan"),
            provinceId = ProvinceId("prov_asym"),
            gender = HeroGender.MALE,
            age = 40,
            traits = listOf("Calm"),
            nativeSocial = NativeSocialSnapshot(
                outgoingLevels = mapOf(HeroId("npc_asym_a") to NativeRelationLevel(RelationLevel.BEST_FRIEND)),
            ),
        )

        val roster = listOf(player, genA, genB, aloofA, aloofB, romM, romF, haterA, admirerB)
        var seq = 0
        val coordinator = SocialDayTickCoordinator(
            seeder = HistoricalRelationSeeder(),
            daily = DailySocialProcessor(random = Random(42), nextCommandId = { CommandId("cmd-${++seq}") }),
            decay = MonthlyDecayProcessor(nextCommandId = { CommandId("cmd-${++seq}") }),
            milestones = MonthlyMajorEventsProcessor(random = Random(42), nextCommandId = { CommandId("cmd-${++seq}") }),
        )

        val settings = SocialSettings() // 100% default settings
        val bonds = linkedMapOf<HeroPair, Relationship>()
        var clock = SocialClock(lastSocialGameDay = 0, lastDecayMonthIndex = GameDate(195, 1, 1).inWholeMonths, historicalSeeded = false)
        var friendshipPromotions = 0

        // Simulate 4 full years (48 months, stepping every 5 days like real bridge ticks)
        val startDay = GameDate(195, 1, 1).gameDay
        for (offset in 0..(372 * 4) step 5) {
            val d = startDay + offset
            val zeroBased = d - 1
            val date = GameDate(zeroBased / 372, (zeroBased % 372) / 31 + 1, zeroBased % 31 + 1)
            val tick = coordinator.plan(DayTickEvent(date, roster), clock, settings)
            val diff = tick.process(
                player = player.heroId,
                existing = bonds,
                pendingMetricPairs = emptySet(),
                activeChoices = emptyList(),
            )
            for (change in diff.changes) {
                when (change) {
                    is SocialChange.Bonds -> change.updatedRelationships.forEach { bonds[it.pair] = it }
                    is SocialChange.Journal -> {
                        if (change.memory.primaryReasonCode == MemoryReasonCode.FRIENDSHIP_PROMOTED) {
                            friendshipPromotions++
                        }
                    }
                    else -> Unit
                }
            }
            clock = SocialClock(diff.nextSocialGameDay, diff.nextDecayMonthIndex, diff.historicalSeeded)
        }

        // 1. Generous pair accumulates all 4 metrics (not stalled at 600) and advances past GOOD_FRIEND / SWORN_BOND
        val genRel = bonds.getValue(HeroPair.of(genA.heroId, genB.heroId))
        assertTrue(genRel.aToB.metrics.respect > 0, "Expected Respect to grow for Generous A -> B")
        assertTrue(genRel.aToB.metrics.approval > 0, "Expected Approval to grow for Generous A -> B")
        assertTrue(genRel.aToB.metrics.gratitude > 0, "Expected Gratitude to grow for Generous A -> B")
        assertTrue(genRel.mutualPoints > 700, "Generous pair should break past 600 Favor cap via 4 metrics (got ${genRel.mutualPoints})")
        assertTrue(friendshipPromotions > 0, "Expected FRIENDSHIP_PROMOTED journal entries during multi-year run")

        // 2. Aloof pair strictly obeys 100/100/100 secondary trait caps and progresses slower than Generous pair
        val aloofRel = bonds.getValue(HeroPair.of(aloofA.heroId, aloofB.heroId))
        assertTrue(aloofRel.aToB.metrics.respect <= 100)
        assertTrue(aloofRel.aToB.metrics.gratitude <= 100)
        assertTrue(aloofRel.aToB.metrics.approval <= 100)
        assertTrue(aloofRel.bToA.metrics.respect <= 100)
        assertTrue(aloofRel.bToA.metrics.gratitude <= 100)
        assertTrue(aloofRel.bToA.metrics.approval <= 100)
        assertTrue(
            genRel.mutualPoints > aloofRel.mutualPoints,
            "Generous pair (${genRel.mutualPoints}) should outpace Aloof pair (${aloofRel.mutualPoints})",
        )

        // 3. Opposite-sex high-compat pair progresses smoothly into romance (LOVER or SPOUSE)
        val romRel = bonds.getValue(HeroPair.of(romM.heroId, romF.heroId))
        assertTrue(
            romRel.specialRole == SpecialRelationType.LOVER || romRel.specialRole == SpecialRelationType.SPOUSE,
            "Expected opposite-sex high-compat pair to form romance under default settings (got role=${romRel.specialRole}, mutual=${romRel.mutualPoints})",
        )

        // 4. Asymmetric Blood Feud pair NEVER forms SWORN_BOND or SPOUSE despite B liking A at +1050
        val asymRel = bonds.getValue(HeroPair.of(haterA.heroId, admirerB.heroId))
        assertNull(asymRel.specialRole, "One-sided admiration must never form sworn/romance while A hates B")
        assertTrue(asymRel.stanceOf(haterA.heroId).total < 0, "Sun Ce's Blood Feud toward Huang Zu should remain hostile")
    }

    @Test
    fun crowdedProvinceSimulationExercisesWeightingJournalDiversityAndBidirectionalLiveNativeEvents() {
        val prov = ProvinceId("prov_yang")
        val cityA = CityId("city_jianye")
        val cityB = CityId("city_wujun")
        val wu = FactionId("wu")
        val liuBiao = FactionId("liubiao")
        val player = HeroSnapshot(
            heroId = HeroId("hero_player"),
            name = "Player",
            factionId = wu,
            provinceId = ProvinceId("prov_other"),
            gender = HeroGender.MALE,
            age = 28,
        )

        // 10 NPCs sharing ONE province with diverse roles, traits, factions, and a Blood Feud.
        val sunCe = HeroSnapshot(
            HeroId("wu_sunce"), "Sun Ce", wu, cityA, prov,
            gender = HeroGender.MALE, age = 24,
            stats = HeroStats(leadership = 92, valor = 95, charm = 90),
            traits = listOf("LikeWine", "LikeForce", "Proud", "HotTempered"),
            nativeSocial = NativeSocialSnapshot(
                outgoingLevels = mapOf(HeroId("lb_huangzu") to NativeRelationLevel(RelationLevel.BLOOD_FEUD)),
                specialRelations = mapOf(HeroId("wu_zhouyu") to SpecialRelationType.SWORN_BOND),
            ),
        )
        val zhouYu = HeroSnapshot(
            HeroId("wu_zhouyu"), "Zhou Yu", wu, cityA, prov,
            gender = HeroGender.MALE, age = 24,
            stats = HeroStats(leadership = 96, intelligence = 95, charm = 94),
            traits = listOf("LikeWine", "LikeBook", "Appreciate"),
            nativeSocial = NativeSocialSnapshot(
                specialRelations = mapOf(HeroId("wu_sunce") to SpecialRelationType.SWORN_BOND),
            ),
        )
        val huangZu = HeroSnapshot(
            HeroId("lb_huangzu"), "Huang Zu", liuBiao, cityB, prov,
            gender = HeroGender.MALE, age = 45,
            stats = HeroStats(leadership = 74, valor = 72),
            traits = listOf("Proud", "CautiousFriends"),
            nativeSocial = NativeSocialSnapshot(
                outgoingLevels = mapOf(HeroId("wu_sunce") to NativeRelationLevel(RelationLevel.BLOOD_FEUD)),
            ),
        )
        val luSu = HeroSnapshot(
            HeroId("wu_lusu"), "Lu Su", wu, cityA, prov,
            gender = HeroGender.MALE, age = 27, isCivil = true,
            stats = HeroStats(leadership = 80, intelligence = 92, politics = 94),
            traits = listOf("LikeFriends", "LikeBook", "Sincere", "Calm"),
        )
        val zhangZhao = HeroSnapshot(
            HeroId("wu_zhangzhao"), "Zhang Zhao", wu, cityA, prov,
            gender = HeroGender.MALE, age = 40, isCivil = true,
            stats = HeroStats(intelligence = 86, politics = 96),
            traits = listOf("LikeBook", "Persistent", "Calm"),
        )
        val taishiCi = HeroSnapshot(
            HeroId("wu_taishici"), "Taishi Ci", wu, cityA, prov,
            gender = HeroGender.MALE, age = 29,
            stats = HeroStats(leadership = 85, valor = 93),
            traits = listOf("LikeForce", "LikeWeapon", "LikeFriends"),
        )
        val ganNing = HeroSnapshot(
            HeroId("wu_ganning"), "Gan Ning", wu, cityB, prov,
            gender = HeroGender.MALE, age = 26,
            stats = HeroStats(leadership = 86, valor = 94),
            traits = listOf("LikeWine", "LikeForce", "HotTempered"),
        )
        val lingTong = HeroSnapshot(
            HeroId("wu_lingtong"), "Ling Tong", wu, cityB, prov,
            gender = HeroGender.MALE, age = 22,
            stats = HeroStats(leadership = 82, valor = 89),
            traits = listOf("LikeWeapon", "Proud"),
            nativeSocial = NativeSocialSnapshot(
                // Historical grudge: Ling Tong starts Antagonistic (-3) toward Gan Ning.
                outgoingLevels = mapOf(HeroId("wu_ganning") to NativeRelationLevel(RelationLevel.ANTAGONISTIC)),
            ),
        )
        val daQiao = HeroSnapshot(
            HeroId("wu_daqiao"), "Da Qiao", wu, cityA, prov,
            gender = HeroGender.FEMALE, age = 21,
            stats = HeroStats(charm = 95, politics = 74),
            traits = listOf("LikeBook", "Gentle"),
            nativeSocial = NativeSocialSnapshot(
                specialRelations = mapOf(HeroId("wu_sunce") to SpecialRelationType.SPOUSE),
            ),
        )
        val xiaoQiao = HeroSnapshot(
            HeroId("wu_xiaoqiao"), "Xiao Qiao", wu, cityA, prov,
            gender = HeroGender.FEMALE, age = 20,
            stats = HeroStats(charm = 95, intelligence = 76),
            traits = listOf("LikeBook", "Gentle"),
            nativeSocial = NativeSocialSnapshot(
                specialRelations = mapOf(HeroId("wu_zhouyu") to SpecialRelationType.SPOUSE),
            ),
        )

        var roster = listOf(player, sunCe, zhouYu, huangZu, luSu, zhangZhao, taishiCi, ganNing, lingTong, daQiao, xiaoQiao)
        var seq = 0
        val coordinator = SocialDayTickCoordinator(
            seeder = HistoricalRelationSeeder(),
            daily = DailySocialProcessor(random = Random(108), nextCommandId = { CommandId("cmd-${++seq}") }),
            decay = MonthlyDecayProcessor(nextCommandId = { CommandId("cmd-${++seq}") }),
            milestones = MonthlyMajorEventsProcessor(random = Random(108), nextCommandId = { CommandId("cmd-${++seq}") }),
        )

        val settings = SocialSettings()
        val bonds = linkedMapOf<HeroPair, Relationship>()
        var baselines = emptyList<io.github.hvtklab.heroai.server.infra.database.entity.NativeOutgoingBaselineEntity>()
        var clock = SocialClock(lastSocialGameDay = 0, lastDecayMonthIndex = GameDate(195, 1, 1).inWholeMonths, historicalSeeded = false)

        val pairVisitCounts = mutableMapOf<HeroPair, Int>()
        val templateKeys = mutableSetOf<String>()
        var liveRiseTriggered = false
        var liveDropTriggered = false

        val startDay = GameDate(195, 1, 1).gameDay
        for (offset in 0..(372 * 3) step 5) {
            val d = startDay + offset
            val zeroBased = d - 1
            val date = GameDate(zeroBased / 372, (zeroBased % 372) / 31 + 1, zeroBased % 31 + 1)

            // Mid-campaign native events at year 2:
            // 1) Story event reconciles Ling Tong -> Gan Ning from ANTAGONISTIC (-3) to FRIEND (+2).
            // 2) Execution creates a fresh BLOOD_FEUD (-6) from Taishi Ci -> Huang Zu.
            if (offset == 370) {
                roster = roster.map { h ->
                    when (h.heroId) {
                        lingTong.heroId -> h.copy(
                            nativeSocial = NativeSocialSnapshot(
                                outgoingLevels = mapOf(ganNing.heroId to NativeRelationLevel(RelationLevel.FRIEND)),
                            ),
                        )
                        taishiCi.heroId -> h.copy(
                            nativeSocial = NativeSocialSnapshot(
                                outgoingLevels = mapOf(huangZu.heroId to NativeRelationLevel(RelationLevel.BLOOD_FEUD)),
                            ),
                        )
                        else -> h
                    }
                }
            }

            // Bidirectional live native outgoing reconcile runs before daily social tick.
            val outgoingDiff = io.github.hvtklab.heroai.server.service.NativeOutgoingReconciler.reconcile(
                campaignKey = "sim",
                playerHeroId = player.heroId,
                gameDay = d,
                heroes = roster,
                deceasedHeroIds = emptySet(),
                existingRelationships = bonds,
                existingBaselines = baselines,
            )
            outgoingDiff.updatedRelationships.forEach { bonds[it.pair] = it }
            if (outgoingDiff.updatedBaselines.isNotEmpty()) {
                val merged = baselines.associateByTo(linkedMapOf()) { it.ownerId to it.partnerId }
                outgoingDiff.updatedBaselines.forEach { merged[it.ownerId to it.partnerId] = it }
                baselines = merged.values.toList()
            }
            if (outgoingDiff.liveRises > 0) liveRiseTriggered = true
            if (outgoingDiff.liveDrops > 0) liveDropTriggered = true
            outgoingDiff.memories.forEach { templateKeys += it.content.templateKey }

            val tick = coordinator.plan(DayTickEvent(date, roster, deceasedHeroIds = emptySet()), clock, settings)
            val diff = tick.process(
                player = player.heroId,
                existing = bonds,
                pendingMetricPairs = emptySet(),
                activeChoices = emptyList(),
            )
            for (change in diff.changes) {
                when (change) {
                    is SocialChange.Bonds -> change.updatedRelationships.forEach { bonds[it.pair] = it }
                    is SocialChange.Journal -> {
                        templateKeys += change.memory.content.templateKey
                        if (change.memory.participantIds.size == 2 &&
                            (change.memory.primaryReasonCode == MemoryReasonCode.SOCIAL_INTERACTION ||
                                change.memory.primaryReasonCode == MemoryReasonCode.SOCIAL_CONFLICT ||
                                change.memory.primaryReasonCode == MemoryReasonCode.FRIENDSHIP_PROMOTED ||
                                change.memory.primaryReasonCode == MemoryReasonCode.HOSTILITY_ESCALATED ||
                                change.memory.primaryReasonCode == MemoryReasonCode.HOSTILITY_EASED)
                        ) {
                            val p = HeroPair.of(change.memory.participantIds[0], change.memory.participantIds[1])
                            pairVisitCounts[p] = (pairVisitCounts[p] ?: 0) + 1
                        }
                    }
                    else -> Unit
                }
            }
            clock = SocialClock(diff.nextSocialGameDay, diff.nextDecayMonthIndex, diff.historicalSeeded)
        }

        // 1. Blood Feud (Sun Ce <-> Huang Zu) remains deeply hostile and meets very rarely in a crowded province.
        val feudPair = HeroPair.of(sunCe.heroId, huangZu.heroId)
        val feudRel = bonds.getValue(feudPair)
        assertTrue(feudRel.stanceOf(sunCe.heroId).total <= -700, "Sun Ce blood feud should stay severe (got ${feudRel.stanceOf(sunCe.heroId).total})")
        assertTrue((pairVisitCounts[feudPair] ?: 0) <= 3, "Blood feud pair should rarely meet (met ${pairVisitCounts[feudPair]} times)")

        // 2. Crowded province spreads interactions broadly (no single married/sworn pair monopolizes all slots).
        val totalVisits = pairVisitCounts.values.sum()
        val maxSinglePairShare = (pairVisitCounts.values.maxOrNull() ?: 0).toDouble() / maxOf(1, totalVisits)
        assertTrue(pairVisitCounts.size >= 15, "Expected broad social network across 10 NPCs (got ${pairVisitCounts.size} pairs)")
        assertTrue(maxSinglePairShare < 0.25, "No single pair should monopolize >25% of province visits (max share=$maxSinglePairShare)")

        // 3. Contextual journal templates show genuine variety (not just generic harmony/conflict).
        val contextualKeys = templateKeys.filter {
            it.startsWith("journal.harmony.") || it.startsWith("journal.conflict.") || it == "journal.asymmetric_snub"
        }
        assertTrue(contextualKeys.size >= 4, "Expected at least 4 distinct contextual journal templates (got $contextualKeys)")

        // 4. Mid-campaign bidirectional native events synced cleanly (both rise and drop).
        assertTrue(liveRiseTriggered, "Expected Ling Tong -> Gan Ning native rise to sync")
        assertTrue(liveDropTriggered, "Expected Taishi Ci -> Huang Zu native Blood Feud drop to sync")
        val taishiFeud = bonds.getValue(HeroPair.of(taishiCi.heroId, huangZu.heroId))
        assertTrue(taishiFeud.stanceOf(taishiCi.heroId).isHostile, "Taishi Ci should become hostile toward Huang Zu after native drop")
        val lingGan = bonds.getValue(HeroPair.of(lingTong.heroId, ganNing.heroId))
        assertTrue(lingGan.stanceOf(lingTong.heroId).total >= 300, "Ling Tong should be reconciled with Gan Ning after native rise")
    }
}
