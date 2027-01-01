package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.common.id.ProvinceId
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.hero.HeroStats
import io.github.hvtklab.heroai.contract.social.observation.NativeBondSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityCalculator
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceType
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.EvidenceCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.domain.social.settings.ConflictLevel
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import io.github.hvtklab.heroai.server.infra.database.entity.BondEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.BondEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity
import io.github.hvtklab.heroai.server.service.NativeOutgoingReconciler
import io.github.hvtklab.heroai.server.service.SocialBondReconciler
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MilestoneRulesAndJournalTest {
    private val alwaysPass = object : Random() {
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextInt(until: Int): Int = 0
    }

    @Test
    fun confessionChanceUsesMinus800With5PercentFloor() {
        assertEquals(5, ConfessionHandler.chance(points = 600, compatibility = 16, charmRatio = 1.0))
        assertEquals(5, ConfessionHandler.chance(points = 650, compatibility = 18, charmRatio = 1.0))
        assertEquals(8, ConfessionHandler.chance(points = 650, compatibility = 24, charmRatio = 1.0))
        assertEquals(18, ConfessionHandler.chance(points = 650, compatibility = 30, charmRatio = 1.0))
    }

    @Test
    fun scoreOffsetsMinCompatWithFloor12() {
        assertEquals(20, BondRules.CONFESSION_PLAYER.effectiveMinCompat(700))
        assertEquals(18, BondRules.CONFESSION_PLAYER.effectiveMinCompat(800))
        assertEquals(16, BondRules.CONFESSION_PLAYER.effectiveMinCompat(900))
        assertEquals(14, BondRules.CONFESSION_PLAYER.effectiveMinCompat(1000))
        assertEquals(14, BondRules.CONFESSION_PLAYER.effectiveMinCompat(1400))
        assertEquals(12, BondRules.CONFESSION_NPC.effectiveMinCompat(900))
        assertTrue(BondRules.CONFESSION_PLAYER.isMet(points = 800, compatibility = 19))
        assertFalse(BondRules.CONFESSION_PLAYER.isMet(points = 787, compatibility = 19))
    }

    @Test
    fun previouslySeveredPairsBlockRomanceAndSworn() {
        val faction = FactionId("wu")
        val heroA = HeroSnapshot(HeroId("a"), "A", factionId = faction, gender = HeroGender.MALE, age = 25, stats = HeroStats(charm = 85))
        val heroB = HeroSnapshot(HeroId("b"), "B", factionId = faction, gender = HeroGender.FEMALE, age = 23, stats = HeroStats(charm = 85))
        val pair = HeroPair.of(heroA.heroId, heroB.heroId)
        val result = MonthlyMajorEventsProcessor(
            random = alwaysPass,
            nextCommandId = { CommandId("cmd-1") },
        ).process(
            event = DayTickEvent(GameDate(195, 7, 1), listOf(heroA, heroB)),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    metrics = RelationMetrics(favor = 1350),
                    compatibility = DynamicCompatibility(social = 6, battle = 12),
                ),
            ),
            playerHeroId = null,
            severedPairs = setOf(pair),
        )
        assertTrue(result.commands.isEmpty())
        assertTrue(result.memories.isEmpty())
    }

    @Test
    fun contextualJournalVariantsCoverAgainstOddsFromLoversBattleBondAndWine() {
        val faction = FactionId("wu")
        val suitor = HeroSnapshot(
            HeroId("s"), "Suitor", factionId = faction, gender = HeroGender.MALE, age = 26,
            stats = HeroStats(charm = 80), traits = listOf("likewine"),
        )
        val target = HeroSnapshot(
            HeroId("t"), "Target", factionId = faction, gender = HeroGender.FEMALE, age = 24,
            stats = HeroStats(charm = 80), traits = listOf("likewine"),
        )
        val pair = HeroPair.of(suitor.heroId, target.heroId)
        val baseCompat = CompatibilityCalculator.evaluate(suitor, target).score

        fun run(bond: BondType?, points: Int, targetCompat: Int, battle: Int = 0) =
            MonthlyMajorEventsProcessor(random = alwaysPass, nextCommandId = { CommandId("cmd-1") }).process(
                event = DayTickEvent(GameDate(195, 7, 1), listOf(suitor, target)),
                existingRelationships = mapOf(
                    pair to Relationship(
                        pair = pair,
                        bond = bond,
                        metrics = RelationMetrics(favor = points),
                        compatibility = DynamicCompatibility(
                            battle = battle,
                            social = (targetCompat - baseCompat - battle).coerceIn(-10, 6),
                        ),
                    ),
                ),
                playerHeroId = null,
            )

        // Low-chance confession -> against_odds
        val againstOdds = run(bond = null, points = 600, targetCompat = 16)
        assertEquals("journal.confession.against_odds", againstOdds.memories.single().content.templateKey)

        // Battle-bond confession -> battle_bond (chance > 15)
        val battleConfess = run(bond = null, points = 850, targetCompat = 30, battle = 8)
        assertEquals("journal.confession.battle_bond", battleConfess.memories.single().content.templateKey)

        // Lovers -> marriage uses from_lovers
        val fromLovers = run(bond = BondType.LOVER, points = 1200, targetCompat = 30)
        assertEquals("journal.marriage.from_lovers", fromLovers.memories.single().content.templateKey)

        // Direct marriage >= 1150 uses default marriage template
        val directMarriage = run(bond = null, points = 1200, targetCompat = 30)
        assertEquals("journal.marriage", directMarriage.memories.single().content.templateKey)

        // Wine sworn (same-sex pair so romance doesn't intercept)
        val broB = target.copy(gender = HeroGender.MALE)
        val swornWine = MonthlyMajorEventsProcessor(random = alwaysPass, nextCommandId = { CommandId("cmd-1") }).process(
            event = DayTickEvent(GameDate(195, 7, 1), listOf(suitor, broB)),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    metrics = RelationMetrics(favor = 1100),
                    compatibility = DynamicCompatibility(social = 6),
                ),
            ),
            playerHeroId = null,
        )
        assertEquals("journal.sworn.wine", swornWine.memories.single().content.templateKey)
    }

    @Test
    fun socialBondReconcilerEmitsDivorcedAndSupersededMemoriesAndTracksSeveredPairs() {
        val player = HeroId("p")
        val a = HeroSnapshot(
            HeroId("a"), "Hero A", gender = HeroGender.MALE,
            nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = emptySet())),
        )
        val b = HeroSnapshot(
            HeroId("b"), "Hero B", gender = HeroGender.FEMALE,
            nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = setOf(HeroId("c")))),
        )
        val c = HeroSnapshot(
            HeroId("c"), "Hero C", gender = HeroGender.MALE,
            nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(sworn = emptySet(), romance = emptyMap(), spouse = setOf(HeroId("b")))),
        )
        val existing = listOf(
            SocialBondEntity(
                id = 1L, campaignKey = "k", heroAId = "a", heroBId = "b",
                bondType = BondType.SPOUSE, status = SocialBondStatus.ACTIVE,
                source = SocialBondSource.NATIVE, startedDay = 100,
            ),
            SocialBondEntity(
                id = 2L, campaignKey = "k", heroAId = "b", heroBId = "c",
                bondType = BondType.BELOVED, status = SocialBondStatus.ACTIVE,
                source = SocialBondSource.NATIVE, startedDay = 100,
            ),
        )
        val edges = listOf(
            BondEvidenceEdgeEntity(campaignKey = "k", ownerId = "b", targetId = "c", source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.SPOUSE, bondType = BondEvidenceType.SPOUSE, observedDay = 200),
            BondEvidenceEdgeEntity(campaignKey = "k", ownerId = "c", targetId = "b", source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.SPOUSE, bondType = BondEvidenceType.SPOUSE, observedDay = 200),
        )
        val coverage = listOf("a", "b", "c").flatMap { owner ->
            listOf(
                BondEvidenceCoverageEntity(campaignKey = "k", ownerId = owner, source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.SWORN, status = EvidenceCoverageStatus.EMPTY, observedDay = 200),
                BondEvidenceCoverageEntity(campaignKey = "k", ownerId = owner, source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.ROMANCE, status = EvidenceCoverageStatus.EMPTY, observedDay = 200),
                BondEvidenceCoverageEntity(
                    campaignKey = "k", ownerId = owner, source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.SPOUSE,
                    status = if (owner == "a") EvidenceCoverageStatus.EMPTY else EvidenceCoverageStatus.PRESENT, observedDay = 200,
                ),
            )
        }
        val diff = SocialBondReconciler.reconcile(
            campaignKey = "k",
            playerHeroId = player,
            gameDay = 200,
            heroes = listOf(a, b, c),
            existingEpisodes = existing,
            activeBondEdges = edges,
            latestBondCoverage = coverage,
            deceasedHeroIds = emptySet(),
        )

        val keys = diff.memories.map { it.content.templateKey }.toSet()
        assertTrue("journal.bond_ended.divorce" in keys)
        assertTrue("journal.marriage.from_lovers" in keys)
        assertTrue(diff.memories.any { it.primaryReasonCode == MemoryReasonCode.BOND_ENDED })

        val severed = SocialBondReconciler.severedPairs(existing, diff)
        assertEquals(setOf(HeroPair.of(HeroId("a"), HeroId("b"))), severed)
    }

    @Test
    fun fiveYearDefaultSimulationProducesHealthyConfessionToMarriageProgression() {
        val faction = FactionId("wu")
        val city = CityId("lujiang")
        val province = ProvinceId("yangzhou")
        val traitPool = listOf(
            listOf("LikeWine", "Appreciate"),
            listOf("LikeBook", "Sincere"),
            listOf("LikeForce", "Grate"),
            listOf("LikeWine", "LikeFriends"),
            listOf("Persistent", "Curious"),
            listOf("Calm", "LikeWise"),
        )
        // Realistic 6-officer city garrison (3 male, 3 female)
        val heroes = (1..6).map { i ->
            HeroSnapshot(
                heroId = HeroId("sim_$i"),
                name = "Hero $i",
                factionId = faction,
                cityId = city,
                provinceId = province,
                gender = if (i % 2 == 0) HeroGender.FEMALE else HeroGender.MALE,
                age = 20 + (i % 6),
                stats = HeroStats(
                    leadership = 78 + (i % 10),
                    valor = 76 + (i % 10),
                    intelligence = 78 + (i % 10),
                    politics = 75 + (i % 10),
                    charm = 80 + (i % 10),
                ),
                traits = traitPool[i % traitPool.size],
            )
        }

        val rng = Random(20261226)
        val settings = SocialSettings()
        val daily = DailySocialProcessor(random = rng, settings = settings)
        val decay = MonthlyDecayProcessor(settings = settings)
        var cmdSeq = 0
        val monthly = MonthlyMajorEventsProcessor(
            random = rng,
            nextCommandId = { CommandId("sim-cmd-${++cmdSeq}") },
            settings = settings,
        )

        // Seed 2 existing acquaintances/friends like a normal scenario start
        val bonds = linkedMapOf<HeroPair, Relationship>()
        val seededPair = HeroPair.of(heroes[0].heroId, heroes[1].heroId)
        bonds[seededPair] = Relationship(
            pair = seededPair,
            metrics = RelationMetrics(favor = 380, respect = 80, gratitude = 60, approval = 60),
        )
        var confessions = 0
        var marriagesFromLovers = 0
        var directMarriages = 0
        var swornBonds = 0
        var againstOddsEvents = 0
        var lastSocialDay = GameDate(195, 1, 1).gameDay
        var lastMonthIndex = GameDate(195, 1, 1).inWholeMonths

        for (year in 195..199) {
            for (month in 1..12) {
                for (day in listOf(7, 14, 21, 28)) {
                    val date = GameDate(year, month, day)
                    val tick = DayTickEvent(date, heroes)
                    for (step in daily.scheduledGameDays(date.gameDay, lastSocialDay)) {
                        for (visit in daily.process(tick, bonds, null, step)) {
                            bonds[visit.updated.pair] = visit.updated
                        }
                        lastSocialDay = step
                    }
                    if (date.inWholeMonths > lastMonthIndex) {
                        for (d in decay.process(date.gameDay, bonds.values.toList(), playerHeroId = null)) {
                            bonds[d.updated.pair] = d.updated
                        }
                        val res = monthly.process(tick, bonds, playerHeroId = null, playerBondsSynced = true)
                        for (u in res.updatedRelationships) bonds[u.pair] = u
                        for (m in res.memories) {
                            when (m.content.templateKey) {
                                "journal.confession", "journal.confession.battle_bond", "journal.confession.against_odds" -> confessions++
                                "journal.marriage.from_lovers" -> marriagesFromLovers++
                                "journal.marriage", "journal.marriage.against_odds" -> directMarriages++
                                "journal.sworn", "journal.sworn.battle_bond", "journal.sworn.wine", "journal.sworn.against_odds" -> swornBonds++
                            }
                            if (m.content.templateKey.endsWith(".against_odds")) againstOddsEvents++
                        }
                        lastMonthIndex = date.inWholeMonths
                    }
                }
            }
        }

        val maxPts = bonds.values.maxOfOrNull { it.mutualPoints } ?: 0
        println(
            "5y_milestone_sim: confessions=$confessions marriagesFromLovers=$marriagesFromLovers " +
                "directMarriages=$directMarriages swornBonds=$swornBonds againstOdds=$againstOddsEvents maxPts=$maxPts",
        )
        assertTrue(confessions >= 1, "Expected organic confessions over 5 years, got $confessions (maxPts=$maxPts)")
        assertTrue(
            marriagesFromLovers + directMarriages >= 1,
            "Expected at least 1 marriage over 5 years (fromLovers=$marriagesFromLovers, direct=$directMarriages)",
        )
        assertTrue(
            marriagesFromLovers >= directMarriages,
            "A1 should prefer confession->marriage over direct marriage (fromLovers=$marriagesFromLovers, direct=$directMarriages)",
        )
    }

    @Test
    fun scoreOffsetsCompatSimulationUnlocksBorderlinePairWhileBlockingIncompatiblePair() {
        val faction = FactionId("wu")
        val city = CityId("lujiang")
        val province = ProvinceId("yangzhou")
        val heroA = HeroSnapshot(
            HeroId("b_a"), "Borderline A", factionId = faction, cityId = city, provinceId = province,
            gender = HeroGender.MALE, age = 25,
            stats = HeroStats(leadership = 80, valor = 80, intelligence = 80, politics = 80, charm = 85),
            traits = listOf("LikeWine", "Proud"),
        )
        // Borderline pair: same faction (+10) + same track (+12) - indifferent (-4) = 18; with social=-4 -> compat=14 (< 16 base)
        val heroBorderline = HeroSnapshot(
            HeroId("b_b"), "Borderline B", factionId = faction, cityId = city, provinceId = province,
            gender = HeroGender.FEMALE, age = 23,
            stats = HeroStats(leadership = 80, valor = 80, intelligence = 80, politics = 80, charm = 85),
            traits = listOf("Indifferent"),
        )
        // Incompatible pair: LikeWine vs HateWine (-12) + Mutual Pride (-10) -> compat <= 10 (< 12 floor)
        val heroClashing = HeroSnapshot(
            HeroId("b_c"), "Clashing C", factionId = faction, cityId = city, provinceId = province,
            gender = HeroGender.FEMALE, age = 24,
            stats = HeroStats(leadership = 80, valor = 80, intelligence = 80, politics = 80, charm = 85),
            traits = listOf("HateWine", "Proud"),
        )
        val borderlinePair = HeroPair.of(heroA.heroId, heroBorderline.heroId)
        val clashingPair = HeroPair.of(heroA.heroId, heroClashing.heroId)
        val borderlineBase = CompatibilityCalculator.evaluate(heroA, heroBorderline).score

        val monthly = MonthlyMajorEventsProcessor(random = alwaysPass, nextCommandId = { CommandId("cmd") })

        // At 650 pts with compat=14: effectiveMinCompat(650)=16 -> blocked
        val blockedEarly = monthly.process(
            event = DayTickEvent(GameDate(195, 7, 1), listOf(heroA, heroBorderline)),
            existingRelationships = mapOf(
                borderlinePair to Relationship(
                    pair = borderlinePair,
                    metrics = RelationMetrics(favor = 650),
                    compatibility = DynamicCompatibility(social = (14 - borderlineBase).coerceIn(-10, 6)),
                ),
            ),
            playerHeroId = null,
        )
        assertTrue(blockedEarly.commands.isEmpty())

        // At 800 pts with compat=14: effectiveMinCompat(800)=12 -> unlocks CONFESS
        val unlockedHighAffinity = monthly.process(
            event = DayTickEvent(GameDate(195, 8, 1), listOf(heroA, heroBorderline)),
            existingRelationships = mapOf(
                borderlinePair to Relationship(
                    pair = borderlinePair,
                    metrics = RelationMetrics(favor = 600, respect = 100, gratitude = 100),
                    compatibility = DynamicCompatibility(social = (14 - borderlineBase).coerceIn(-10, 6)),
                ),
            ),
            playerHeroId = null,
        )
        assertEquals(BondType.BELOVED, unlockedHighAffinity.updatedRelationships.single().bond)

        // Clashing pair (compat < 12 floor) stays blocked even at 1350 pts
        val clashingBlocked = monthly.process(
            event = DayTickEvent(GameDate(195, 9, 1), listOf(heroA, heroClashing)),
            existingRelationships = mapOf(
                clashingPair to Relationship(
                    pair = clashingPair,
                    metrics = RelationMetrics(favor = 800, respect = 200, gratitude = 200, approval = 150),
                    compatibility = DynamicCompatibility(social = 0),
                ),
            ),
            playerHeroId = null,
        )
        assertTrue(clashingBlocked.commands.isEmpty())
    }

    @Test
    fun divorcedPairStaysBlockedWhileWidowedHeroCanRemarry() {
        val faction = FactionId("wu")
        val player = HeroId("p")
        val divorcedA = HeroSnapshot(HeroId("d_a"), "Divorced A", factionId = faction, gender = HeroGender.MALE, age = 28, stats = HeroStats(charm = 85))
        val divorcedB = HeroSnapshot(HeroId("d_b"), "Divorced B", factionId = faction, gender = HeroGender.FEMALE, age = 26, stats = HeroStats(charm = 85))
        val widow = HeroSnapshot(HeroId("w_a"), "Widow", factionId = faction, gender = HeroGender.FEMALE, age = 27, stats = HeroStats(charm = 85))
        val newSuitor = HeroSnapshot(HeroId("w_b"), "New Suitor", factionId = faction, gender = HeroGender.MALE, age = 29, stats = HeroStats(charm = 85))
        val deadSpouse = HeroId("dead_spouse")

        val existingRows = listOf(
            SocialBondEntity(
                id = 10L, campaignKey = "k", heroAId = divorcedA.heroId.value, heroBId = divorcedB.heroId.value,
                bondType = BondType.SPOUSE, status = SocialBondStatus.ACTIVE,
                source = SocialBondSource.NATIVE, startedDay = 100,
            ),
            SocialBondEntity(
                id = 11L, campaignKey = "k", heroAId = deadSpouse.value, heroBId = widow.heroId.value,
                bondType = BondType.SPOUSE, status = SocialBondStatus.ACTIVE,
                source = SocialBondSource.NATIVE, startedDay = 100,
            ),
        )
        val edges = listOf(
            BondEvidenceEdgeEntity(campaignKey = "k", ownerId = widow.heroId.value, targetId = deadSpouse.value, source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.SPOUSE, bondType = BondEvidenceType.SPOUSE, observedDay = 200),
        )
        val coverage = listOf(divorcedA.heroId.value, divorcedB.heroId.value, widow.heroId.value, newSuitor.heroId.value).flatMap { owner ->
            listOf(
                BondEvidenceCoverageEntity(campaignKey = "k", ownerId = owner, source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.SWORN, status = EvidenceCoverageStatus.EMPTY, observedDay = 200),
                BondEvidenceCoverageEntity(campaignKey = "k", ownerId = owner, source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.ROMANCE, status = EvidenceCoverageStatus.EMPTY, observedDay = 200),
                BondEvidenceCoverageEntity(
                    campaignKey = "k", ownerId = owner, source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.SPOUSE,
                    status = if (owner == widow.heroId.value) EvidenceCoverageStatus.PRESENT else EvidenceCoverageStatus.EMPTY, observedDay = 200,
                ),
            )
        }
        val diff = SocialBondReconciler.reconcile(
            campaignKey = "k",
            playerHeroId = player,
            gameDay = 200,
            heroes = listOf(
                divorcedA.copy(nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(emptySet(), emptyMap(), emptySet()))),
                divorcedB.copy(nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(emptySet(), emptyMap(), emptySet()))),
                widow.copy(nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(emptySet(), emptyMap(), setOf(deadSpouse)))),
                newSuitor.copy(nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(emptySet(), emptyMap(), emptySet()))),
            ),
            existingEpisodes = existingRows,
            activeBondEdges = edges,
            latestBondCoverage = coverage,
            deceasedHeroIds = setOf(deadSpouse),
        )
        assertTrue(diff.memories.any { it.content.templateKey == "journal.bond_ended.divorce" })

        val severed = SocialBondReconciler.severedPairs(existingRows, diff)
        val divorcedPair = HeroPair.of(divorcedA.heroId, divorcedB.heroId)
        val remarryPair = HeroPair.of(widow.heroId, newSuitor.heroId)
        assertTrue(divorcedPair in severed)
        assertFalse(remarryPair in severed)

        val monthly = MonthlyMajorEventsProcessor(random = alwaysPass, nextCommandId = { CommandId("cmd") })
        val res = monthly.process(
            event = DayTickEvent(GameDate(195, 10, 1), listOf(divorcedA, divorcedB, widow, newSuitor)),
            existingRelationships = mapOf(
                divorcedPair to Relationship(pair = divorcedPair, metrics = RelationMetrics(favor = 1400), compatibility = DynamicCompatibility(social = 6)),
                remarryPair to Relationship(pair = remarryPair, metrics = RelationMetrics(favor = 900), compatibility = DynamicCompatibility(social = 6)),
            ),
            playerHeroId = null,
            severedPairs = severed,
        )
        assertTrue(res.updatedRelationships.none { it.pair == divorcedPair })
        assertEquals(BondType.BELOVED, res.updatedRelationships.single { it.pair == remarryPair }.bond)
    }

    @Test
    fun conflictNoneAndMutedNpcBannersSimulationProducesZeroConflictsAndZeroBanners() {
        val faction = FactionId("wu")
        val city = CityId("lujiang")
        val province = ProvinceId("yangzhou")
        val heroes = listOf(
            HeroSnapshot(HeroId("q1"), "Q1", factionId = faction, cityId = city, provinceId = province, gender = HeroGender.MALE, age = 24, stats = HeroStats(charm = 85), traits = listOf("Proud", "LikeWine")),
            HeroSnapshot(HeroId("q2"), "Q2", factionId = faction, cityId = city, provinceId = province, gender = HeroGender.FEMALE, age = 22, stats = HeroStats(charm = 85), traits = listOf("Proud", "HateWine")),
            HeroSnapshot(HeroId("q3"), "Q3", factionId = faction, cityId = city, provinceId = province, gender = HeroGender.MALE, age = 25, stats = HeroStats(charm = 85), traits = listOf("LikeWine")),
            HeroSnapshot(HeroId("q4"), "Q4", factionId = faction, cityId = city, provinceId = province, gender = HeroGender.FEMALE, age = 23, stats = HeroStats(charm = 85), traits = listOf("LikeWine")),
        )
        val rng = Random(42)
        val settings = SocialSettings(
            conflictLevel = ConflictLevel.NONE,
            showNpcMilestoneNotifications = false,
        )
        val daily = DailySocialProcessor(random = rng, settings = settings)
        var seq = 0
        val monthly = MonthlyMajorEventsProcessor(random = rng, nextCommandId = { CommandId("q-${++seq}") }, settings = settings)

        val pair34 = HeroPair.of(heroes[2].heroId, heroes[3].heroId)
        val bonds = linkedMapOf(
            pair34 to Relationship(pair = pair34, metrics = RelationMetrics(favor = 620), compatibility = DynamicCompatibility(social = 6)),
        )
        var conflicts = 0
        var banners = 0
        var setRelations = 0
        var lastDay = GameDate(195, 1, 1).gameDay
        var lastMonth = GameDate(195, 1, 1).inWholeMonths

        for (year in 195..197) {
            for (month in 1..12) {
                for (day in listOf(7, 14, 21, 28)) {
                    val date = GameDate(year, month, day)
                    val tick = DayTickEvent(date, heroes)
                    for (step in daily.scheduledGameDays(date.gameDay, lastDay)) {
                        for (visit in daily.process(tick, bonds, null, step)) {
                            bonds[visit.updated.pair] = visit.updated
                            if (visit.primaryReasonCode == MemoryReasonCode.SOCIAL_CONFLICT) conflicts++
                        }
                        lastDay = step
                    }
                    if (date.inWholeMonths > lastMonth) {
                        val res = monthly.process(tick, bonds, playerHeroId = null, playerBondsSynced = true)
                        for (u in res.updatedRelationships) bonds[u.pair] = u
                        banners += res.commands.count { it is ShowNotificationCommand }
                        setRelations += res.commands.count { it is SetRelationCommand }
                        lastMonth = date.inWholeMonths
                    }
                }
            }
        }
        assertEquals(0, conflicts, "ConflictLevel.NONE must produce 0 conflicts even with Proud+WineClash traits")
        assertEquals(0, banners, "showNpcMilestoneNotifications=false must suppress all NPC ShowNotificationCommand banners")
        assertTrue(setRelations >= 1, "NPC milestones must still emit SetRelationCommand when banners are muted")
    }

    @Test
    fun reconcileSweepsUnmarriedNpcLoversToBelovedWhilePreservingMarriedAffairs() {
        val player = HeroId("p")
        val singleA = HeroSnapshot(
            HeroId("s_a"), "Single A", gender = HeroGender.MALE,
            nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(emptySet(), mapOf(HeroId("s_b") to BondType.LOVER), emptySet())),
        )
        val singleB = HeroSnapshot(
            HeroId("s_b"), "Single B", gender = HeroGender.FEMALE,
            nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(emptySet(), mapOf(HeroId("s_a") to BondType.LOVER), emptySet())),
        )
        val simA = HeroSnapshot(
            HeroId("sim_a"), "Sim A", gender = HeroGender.MALE,
            nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(emptySet(), emptyMap(), emptySet())),
        )
        val simB = HeroSnapshot(
            HeroId("sim_b"), "Sim B", gender = HeroGender.FEMALE,
            nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(emptySet(), emptyMap(), emptySet())),
        )
        val marriedM = HeroSnapshot(
            HeroId("m_m"), "Married M", gender = HeroGender.MALE,
            nativeSocial = NativeSocialSnapshot(
                bonds = NativeBondSnapshot(
                    sworn = emptySet(),
                    romance = mapOf(HeroId("affair_f") to BondType.LOVER),
                    spouse = setOf(HeroId("m_wife")),
                ),
            ),
        )
        val marriedWife = HeroSnapshot(
            HeroId("m_wife"), "Wife", gender = HeroGender.FEMALE,
            nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(emptySet(), emptyMap(), setOf(HeroId("m_m")))),
        )
        val affairF = HeroSnapshot(
            HeroId("affair_f"), "Affair F", gender = HeroGender.FEMALE,
            nativeSocial = NativeSocialSnapshot(bonds = NativeBondSnapshot(emptySet(), mapOf(HeroId("m_m") to BondType.LOVER), emptySet())),
        )
        val heroes = listOf(singleA, singleB, simA, simB, marriedM, marriedWife, affairF)

        val existingBonds = listOf(
            SocialBondEntity(
                id = 1L, campaignKey = "k", heroAId = "sim_a", heroBId = "sim_b",
                bondType = BondType.LOVER, status = SocialBondStatus.ACTIVE,
                source = SocialBondSource.SIMULATION, startedDay = 120,
            ),
        )
        val edges = listOf(
            BondEvidenceEdgeEntity(campaignKey = "k", ownerId = "s_a", targetId = "s_b", source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.ROMANCE, bondType = BondEvidenceType.LOVER, observedDay = 200),
            BondEvidenceEdgeEntity(campaignKey = "k", ownerId = "s_b", targetId = "s_a", source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.ROMANCE, bondType = BondEvidenceType.LOVER, observedDay = 200),
            BondEvidenceEdgeEntity(campaignKey = "k", ownerId = "m_m", targetId = "m_wife", source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.SPOUSE, bondType = BondEvidenceType.SPOUSE, observedDay = 200),
            BondEvidenceEdgeEntity(campaignKey = "k", ownerId = "m_wife", targetId = "m_m", source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.SPOUSE, bondType = BondEvidenceType.SPOUSE, observedDay = 200),
            BondEvidenceEdgeEntity(campaignKey = "k", ownerId = "m_m", targetId = "affair_f", source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.ROMANCE, bondType = BondEvidenceType.LOVER, observedDay = 200),
            BondEvidenceEdgeEntity(campaignKey = "k", ownerId = "affair_f", targetId = "m_m", source = BondEvidenceSource.LIVE, slot = BondEvidenceSlot.ROMANCE, bondType = BondEvidenceType.LOVER, observedDay = 200),
        )
        val bondDiff = SocialBondReconciler.reconcile(
            campaignKey = "k",
            playerHeroId = player,
            gameDay = 200,
            heroes = heroes,
            existingEpisodes = existingBonds,
            activeBondEdges = edges,
            latestBondCoverage = emptyList(),
            deceasedHeroIds = emptySet(),
        )
        // Native unmarried LOVER preserved without overwriting (D12); simulation LOVER untouched without absent coverage.
        assertTrue(bondDiff.inserts.any { it.heroAId == "s_a" && it.heroBId == "s_b" && it.bondType == BondType.LOVER })
        assertTrue(bondDiff.inserts.any { it.heroAId == "affair_f" && it.heroBId == "m_m" && it.bondType == BondType.LOVER })
        assertTrue(bondDiff.endings.isEmpty())
        assertTrue(bondDiff.memories.isEmpty())

        val singlePair = HeroPair.of(singleA.heroId, singleB.heroId)
        val affairPair = HeroPair.of(marriedM.heroId, affairF.heroId)
        val outgoingDiff = NativeOutgoingReconciler.reconcile(
            campaignKey = "k",
            playerHeroId = player,
            gameDay = 200,
            heroes = heroes,
            deceasedHeroIds = emptySet(),
            existingRelationships = mapOf(
                singlePair to Relationship(
                    pair = singlePair,
                    bond = BondType.LOVER,
                    metrics = RelationMetrics(favor = 720),
                    stage = RelationStage.LOVER,
                ),
                affairPair to Relationship(
                    pair = affairPair,
                    bond = BondType.LOVER,
                    metrics = RelationMetrics(favor = 720),
                    stage = RelationStage.LOVER,
                ),
            ),
            existingBaselines = emptyList(),
        )
        // Directly confirmed native LOVER must NOT be overwritten to BELOVED (D12).
        assertEquals(0, outgoingDiff.normalizedUnmarriedLovers)
        assertTrue(outgoingDiff.updatedRelationships.none { it.pair == singlePair })
        assertTrue(outgoingDiff.updatedRelationships.none { it.pair == affairPair })
    }
}
