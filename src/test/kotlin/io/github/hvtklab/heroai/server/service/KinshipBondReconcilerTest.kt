package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SiblingRole
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativeFamilySnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeScenarioProfileSnapshot
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.CuratedGenealogyCatalogue
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.VanillaCampaignVerifier
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.model.FamilyCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationSource
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationStatus
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceCoverageEntity
import io.github.hvtklab.heroai.server.infra.database.entity.FamilyEvidenceEdgeEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SpecialRelationEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KinshipBondReconcilerTest {
    private val player = HeroId("player")
    private val caoCao = HeroId(CuratedGenealogyCatalogue.CAO_CAO_ID)
    private val caoDe = HeroId(CuratedGenealogyCatalogue.CAO_DE_ID)
    private val caoRen = HeroId(CuratedGenealogyCatalogue.CAO_REN_ID)
    private val caoChun = HeroId(CuratedGenealogyCatalogue.CAO_CHUN_ID)
    private val caoSong = HeroId(CuratedGenealogyCatalogue.CAO_SONG_ID)
    private val campaign = "camp-f6"

    private fun verifiedCaoProfile() = NativeScenarioProfileSnapshot(
        profileId = VanillaCampaignVerifier.VANILLA_PROFILE_ID,
        heroCatalogueSha256 = VanillaCampaignVerifier.EXPECTED_HERO_SHA256,
        storyHeroCatalogueSha256 = VanillaCampaignVerifier.EXPECTED_STORY_HERO_SHA256,
        gentryCatalogueSha256 = VanillaCampaignVerifier.EXPECTED_GENTRY_SHA256,
        anchorFamilies = mapOf(
            caoCao to NativeFamilySnapshot(setOf(caoSong), emptySet(), emptySet(), mapOf(caoDe to SiblingRole.SIBLING)),
            caoDe to NativeFamilySnapshot(setOf(caoSong), emptySet(), emptySet(), mapOf(caoCao to SiblingRole.SIBLING)),
            caoSong to NativeFamilySnapshot(emptySet(), emptySet(), setOf(caoCao, caoDe), emptyMap()),
            caoRen to NativeFamilySnapshot(emptySet(), emptySet(), emptySet(), mapOf(caoChun to SiblingRole.SIBLING)),
            caoChun to NativeFamilySnapshot(emptySet(), emptySet(), emptySet(), mapOf(caoRen to SiblingRole.SIBLING)),
        ),
    )

    private fun caoFamilyEvidence(day: Int = 100): PreparedFamilyEvidence {
        val edges = listOf(
            FamilyEvidenceEdgeEntity(campaignKey = campaign, ownerId = caoCao.value, targetId = caoSong.value, source = FamilyEvidenceSource.SCENARIO, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
            FamilyEvidenceEdgeEntity(campaignKey = campaign, ownerId = caoDe.value, targetId = caoSong.value, source = FamilyEvidenceSource.SCENARIO, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
            FamilyEvidenceEdgeEntity(campaignKey = campaign, ownerId = caoCao.value, targetId = caoDe.value, source = FamilyEvidenceSource.SCENARIO, slot = FamilyEvidenceSlot.SIBLINGS, role = FamilyEdgeRole.BROTHER, observedDay = 1),
            FamilyEvidenceEdgeEntity(campaignKey = campaign, ownerId = caoRen.value, targetId = caoChun.value, source = FamilyEvidenceSource.SCENARIO, slot = FamilyEvidenceSlot.SIBLINGS, role = FamilyEdgeRole.BROTHER, observedDay = 1),
        )
        return PreparedFamilyEvidence.prepare(campaign, day, edges, scenarioId = "S10102", scenarioProfile = verifiedCaoProfile())
    }

    @Test
    fun downgradesExtendedAndDirectNpcKinBondsWhileSkippingPlayerAndSpouseAndDisputed() {
        var seq = 0
        val evidence = caoFamilyEvidence()

        val cousinPair = HeroPair.of(caoCao, caoRen)
        val siblingPair = HeroPair.of(caoCao, caoDe)
        val playerCousinPair = HeroPair.of(player, caoRen)
        val spouseCousinPair = HeroPair.of(caoDe, caoChun)

        val heroes = listOf(
            HeroSnapshot(player, "Player", gender = HeroGender.MALE),
            HeroSnapshot(
                caoCao, "Cao Cao", gender = HeroGender.MALE,
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = mapOf(
                        caoRen to SpecialRelationType.SWORN_BOND,
                        caoDe to SpecialRelationType.BROTHER,
                    ),
                    mutableBonds = mapOf(caoDe to setOf(BondType.SWORN_BOND)),
                ),
            ),
            HeroSnapshot(
                caoDe, "Cao De", gender = HeroGender.MALE,
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = mapOf(caoChun to SpecialRelationType.SPOUSE),
                ),
            ),
            HeroSnapshot(
                caoRen, "Cao Ren", gender = HeroGender.MALE,
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = mapOf(player to SpecialRelationType.SWORN_BOND),
                ),
            ),
            HeroSnapshot(caoChun, "Cao Chun", gender = HeroGender.MALE),
        )

        val relationships = mapOf(
            cousinPair to Relationship(
                pair = cousinPair,
                specialRole = SpecialRelationType.SWORN_BOND,
                aToB = DirectionalStance(RelationMetrics(favor = 1200), RelationStage.BROTHER),
                bToA = DirectionalStance(RelationMetrics(favor = 750), RelationStage.BROTHER),
            ),
            siblingPair to Relationship(
                pair = siblingPair,
                specialRole = SpecialRelationType.SWORN_BOND,
                aToB = DirectionalStance(RelationMetrics(favor = 1100), RelationStage.BROTHER),
                bToA = DirectionalStance(RelationMetrics(favor = 1100), RelationStage.BROTHER),
            ),
            playerCousinPair to Relationship(
                pair = playerCousinPair,
                specialRole = SpecialRelationType.SWORN_BOND,
                metrics = RelationMetrics(favor = 1200),
            ),
            spouseCousinPair to Relationship(
                pair = spouseCousinPair,
                specialRole = SpecialRelationType.SPOUSE,
                metrics = RelationMetrics(favor = 1200),
            ),
        )

        val specialRows = listOf(
            SpecialRelationEntity(id = 1, campaignKey = campaign, ownerId = cousinPair.heroA.value, partnerId = cousinPair.heroB.value, role = SpecialRelationType.SWORN_BOND, status = SpecialRelationStatus.ACTIVE, source = SpecialRelationSource.NATIVE, startedDay = 1),
            SpecialRelationEntity(id = 2, campaignKey = campaign, ownerId = siblingPair.heroA.value, partnerId = siblingPair.heroB.value, role = SpecialRelationType.SWORN_BOND, status = SpecialRelationStatus.ACTIVE, source = SpecialRelationSource.NATIVE, startedDay = 1),
            SpecialRelationEntity(id = 3, campaignKey = campaign, ownerId = playerCousinPair.heroA.value, partnerId = playerCousinPair.heroB.value, role = SpecialRelationType.SWORN_BOND, status = SpecialRelationStatus.ACTIVE, source = SpecialRelationSource.NATIVE, startedDay = 1),
            SpecialRelationEntity(id = 4, campaignKey = campaign, ownerId = spouseCousinPair.heroA.value, partnerId = spouseCousinPair.heroB.value, role = SpecialRelationType.SPOUSE, status = SpecialRelationStatus.ACTIVE, source = SpecialRelationSource.NATIVE, startedDay = 1),
        )

        val diff = KinshipBondReconciler.reconcile(
            playerHeroId = player,
            gameDay = 100,
            heroes = heroes,
            relationships = relationships,
            activeSpecialRows = specialRows,
            familyEvidence = evidence,
            pendingBondPairs = emptySet(),
            nextCommandId = { CommandId("rev-${++seq}") },
        )

        // Endings: only cousin (id=1) and direct sibling (id=2); player (id=3) and SPOUSE (id=4) untouched.
        assertEquals(setOf(1L, 2L), diff.endings.map { it.id }.toSet())
        assertTrue(diff.endings.all { it.endReason == SpecialRelationEndReason.REVOKED_KINSHIP })

        // Extended cousin: specialRole=null, friendship stage capped, positive directional RelationLevel restored.
        val updatedCousin = diff.updatedRelationships.single { it.pair == cousinPair }
        assertNull(updatedCousin.specialRole)
        assertEquals(1200, updatedCousin.aToB.total)
        assertEquals(750, updatedCousin.bToA.total)
        assertEquals(RelationStage.BEST_FRIEND, updatedCousin.aToB.stage)
        assertEquals(RelationStage.GOOD_FRIEND, updatedCousin.bToA.stage)
        val cousinCmd = diff.commands.single { it.pair == cousinPair }
        assertEquals(BondType.SWORN_BOND, cousinCmd.relation)
        assertEquals(RelationLevel.BEST_FRIEND, cousinCmd.restoredLevelAToB)
        assertEquals(RelationLevel.GOOD_FRIEND, cousinCmd.restoredLevelBToA)

        // Direct native sibling: restored to BROTHER + SAME_BLOOD with null restored levels.
        val updatedSibling = diff.updatedRelationships.single { it.pair == siblingPair }
        assertEquals(SpecialRelationType.BROTHER, updatedSibling.specialRole)
        assertEquals(RelationStage.SAME_BLOOD, updatedSibling.aToB.stage)
        val siblingCmd = diff.commands.single { it.pair == siblingPair }
        assertNull(siblingCmd.restoredLevelAToB)
        assertNull(siblingCmd.restoredLevelBToA)

        // Pending bond guard suppresses duplicate revocation commands.
        val pendingDiff = KinshipBondReconciler.reconcile(
            playerHeroId = player,
            gameDay = 100,
            heroes = heroes,
            relationships = relationships,
            activeSpecialRows = specialRows,
            familyEvidence = evidence,
            pendingBondPairs = setOf(cousinPair, siblingPair),
            nextCommandId = { CommandId("rev-dup-${++seq}") },
        )
        assertTrue(pendingDiff.commands.isEmpty())
    }

    @Test
    fun leavesDisputedAndClanOnlyPairsUntouched() {
        val a = HeroId("a")
        val b = HeroId("b")
        val pair = HeroPair.of(a, b)
        val disputed = PreparedFamilyEvidence.prepare(
            campaign, 100,
            listOf(
                FamilyEvidenceEdgeEntity(campaignKey = campaign, ownerId = "a", targetId = "p1", source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
                FamilyEvidenceEdgeEntity(campaignKey = campaign, ownerId = "a", targetId = "p2", source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 2),
                FamilyEvidenceEdgeEntity(campaignKey = campaign, ownerId = "b", targetId = "p1", source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
            ),
        )
        val diff = KinshipBondReconciler.reconcile(
            playerHeroId = player,
            gameDay = 100,
            heroes = listOf(HeroSnapshot(a, "A"), HeroSnapshot(b, "B")),
            relationships = mapOf(pair to Relationship(pair, specialRole = SpecialRelationType.SWORN_BOND, metrics = RelationMetrics(favor = 1200))),
            activeSpecialRows = emptyList(),
            familyEvidence = disputed,
            pendingBondPairs = emptySet(),
            nextCommandId = { CommandId("cmd-never") },
        )
        assertTrue(diff.isEmpty)
    }

    @Test
    fun t09_t10_graphOnlyFatherChildRestoresSameBloodAndNullLevels() {
        val child = HeroId("a_child")
        val father = HeroId("b_father")
        val pair = HeroPair.of(child, father)
        val evidence = PreparedFamilyEvidence.prepare(
            campaign, 100,
            listOf(
                FamilyEvidenceEdgeEntity(
                    campaignKey = campaign,
                    ownerId = child.value,
                    targetId = father.value,
                    source = FamilyEvidenceSource.LIVE,
                    slot = FamilyEvidenceSlot.FATHERS,
                    role = FamilyEdgeRole.FATHER,
                    observedDay = 1,
                ),
            ),
        )
        // Only the graph identifies the father. Neither direction supplies a scalar role.
        val heroes = listOf(
            HeroSnapshot(
                child, "Child", gender = HeroGender.MALE,
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = emptyMap(),
                    mutableBonds = mapOf(father to setOf(BondType.SWORN_BOND)),
                ),
            ),
            HeroSnapshot(
                father, "Father", gender = HeroGender.MALE,
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = emptyMap(),
                    mutableBonds = mapOf(child to setOf(BondType.SWORN_BOND)),
                ),
            ),
        )
        val diff = KinshipBondReconciler.reconcile(
            playerHeroId = player,
            gameDay = 100,
            heroes = heroes,
            relationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    specialRole = SpecialRelationType.SWORN_BOND,
                    aToB = DirectionalStance(RelationMetrics(favor = 750), RelationStage.BROTHER),
                    bToA = DirectionalStance(RelationMetrics(favor = 750), RelationStage.BROTHER),
                ),
            ),
            activeSpecialRows = listOf(
                SpecialRelationEntity(id = 10, campaignKey = campaign, ownerId = child.value, partnerId = father.value, role = SpecialRelationType.SWORN_BOND, status = SpecialRelationStatus.ACTIVE, source = SpecialRelationSource.NATIVE, startedDay = 1),
            ),
            familyEvidence = evidence,
            pendingBondPairs = emptySet(),
            nextCommandId = { CommandId("rev-fc") },
        )
        val updated = diff.updatedRelationships.single()
        assertEquals(SpecialRelationType.FATHER, updated.specialRole)
        assertEquals(SpecialRelationType.CHILD, diff.repairs.getValue(pair).reverse)
        assertEquals(RelationStage.SAME_BLOOD, updated.aToB.stage)
        assertEquals(RelationStage.SAME_BLOOD, updated.bToA.stage)
        val cmd = diff.commands.single()
        assertNull(cmd.restoredLevelAToB)
        assertNull(cmd.restoredLevelBToA)
    }

    @Test
    fun t11_t12_extendedKinCapsAtBestFriendAndStaleLocalRowsCloseWithoutCommand() {
        val evidence = caoFamilyEvidence()
        val pair = HeroPair.of(caoCao, caoRen)
        val heroes = listOf(
            HeroSnapshot(
                caoCao, "Cao Cao", gender = HeroGender.MALE,
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = emptyMap(),
                    mutableBonds = mapOf(caoRen to setOf(BondType.SWORN_BOND)),
                ),
            ),
            HeroSnapshot(
                caoRen, "Cao Ren", gender = HeroGender.MALE,
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = emptyMap(),
                    mutableBonds = mapOf(caoCao to setOf(BondType.SWORN_BOND)),
                ),
            ),
        )
        val diff = KinshipBondReconciler.reconcile(
            playerHeroId = player,
            gameDay = 100,
            heroes = heroes,
            relationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    specialRole = SpecialRelationType.SWORN_BOND,
                    aToB = DirectionalStance(RelationMetrics(favor = 1500), RelationStage.BROTHER),
                    bToA = DirectionalStance(RelationMetrics(favor = 750), RelationStage.BROTHER),
                ),
            ),
            activeSpecialRows = listOf(
                SpecialRelationEntity(id = 20, campaignKey = campaign, ownerId = pair.heroA.value, partnerId = pair.heroB.value, role = SpecialRelationType.SWORN_BOND, status = SpecialRelationStatus.ACTIVE, source = SpecialRelationSource.NATIVE, startedDay = 1),
            ),
            familyEvidence = evidence,
            pendingBondPairs = emptySet(),
            nextCommandId = { CommandId("rev-ext") },
        )
        val cmd = diff.commands.single()
        // 1500 caps at BEST_FRIEND (never BONDED); 750 maps to GOOD_FRIEND; totals preserved.
        assertEquals(RelationLevel.BEST_FRIEND, cmd.restoredLevelAToB)
        assertEquals(RelationLevel.GOOD_FRIEND, cmd.restoredLevelBToA)
        val updated = diff.updatedRelationships.single()
        assertEquals(RelationLevel.BEST_FRIEND, updated.aToB.level)
        assertEquals(4, updated.level)
        assertEquals(RelationLevel.GOOD_FRIEND, updated.bToA.level)
        assertEquals(1500, updated.aToB.total)
        assertEquals(750, updated.bToA.total)

        // Complete empty mutableBonds -> closes stale rows locally with REVOKED_KINSHIP and NO native command.
        val cleanHeroes = heroes.map { it.copy(nativeSocial = NativeSocialSnapshot(specialRelations = emptyMap(), mutableBonds = emptyMap())) }
        val staleDiff = KinshipBondReconciler.reconcile(
            playerHeroId = player,
            gameDay = 101,
            heroes = cleanHeroes,
            relationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    specialRole = SpecialRelationType.SWORN_BOND,
                    aToB = DirectionalStance(RelationMetrics(favor = 1500), RelationStage.BROTHER),
                    bToA = DirectionalStance(RelationMetrics(favor = 750), RelationStage.BROTHER),
                ),
            ),
            activeSpecialRows = listOf(
                SpecialRelationEntity(id = 21, campaignKey = campaign, ownerId = pair.heroA.value, partnerId = pair.heroB.value, role = SpecialRelationType.SWORN_BOND, status = SpecialRelationStatus.ACTIVE, source = SpecialRelationSource.NATIVE, startedDay = 1),
            ),
            familyEvidence = evidence,
            pendingBondPairs = emptySet(),
            nextCommandId = { CommandId("rev-never") },
        )
        assertEquals(listOf(21L), staleDiff.endings.map { it.id })
        assertEquals(SpecialRelationEndReason.REVOKED_KINSHIP, staleDiff.endings.single().endReason)
        assertTrue(staleDiff.commands.isEmpty())
    }

    @Test
    fun friendshipBoundaryPreservesScoresAndUnrelatedLevels() {
        for (points in listOf(-50, 0, 99, 100, 299, 300, 599, 600, 999, 1000, 1299, 1300, 1301)) {
            val ordinary = DirectionalStance(RelationMetrics(favor = points))
            val repaired = ordinary.copy(capAtBestFriend = true)
            assertEquals(minOf(4, ordinary.level.tier), repaired.level.tier)
            assertEquals(points, repaired.total)
            if (points >= 1300) assertEquals(RelationLevel.BONDED, ordinary.level)
        }
    }

    @Test
    fun t15_t16_t17_sharedChildPolicyProtectsOrDefersRomanceAndPreservesSpouse() {
        val a = HeroId("a")
        val b = HeroId("b")
        val shared = HeroId("p_shared")
        val deadChild = HeroId("c_deceased_off_roster")
        val pair = HeroPair.of(a, b)

        val baseSiblingEdges = listOf(
            FamilyEvidenceEdgeEntity(campaignKey = campaign, ownerId = a.value, targetId = shared.value, source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
            FamilyEvidenceEdgeEntity(campaignKey = campaign, ownerId = b.value, targetId = shared.value, source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
        )
        val loverHeroes = listOf(
            HeroSnapshot(a, "A", gender = HeroGender.MALE, nativeSocial = NativeSocialSnapshot(mutableBonds = mapOf(b to setOf(BondType.LOVER)))),
            HeroSnapshot(b, "B", gender = HeroGender.FEMALE, nativeSocial = NativeSocialSnapshot(mutableBonds = mapOf(a to setOf(BondType.LOVER)))),
        )
        val loverRel = mapOf(pair to Relationship(pair, specialRole = SpecialRelationType.LOVER, metrics = RelationMetrics(favor = 900)))
        val loverRow = listOf(SpecialRelationEntity(id = 30, campaignKey = campaign, ownerId = a.value, partnerId = b.value, role = SpecialRelationType.LOVER, status = SpecialRelationStatus.ACTIVE, source = SpecialRelationSource.NATIVE, startedDay = 1))

        // T15: shared deceased/off-roster child PRESENT -> LOVER preserved, SWORN_BOND still revoked.
        val withChild = PreparedFamilyEvidence.prepare(
            campaign, 100,
            baseSiblingEdges + listOf(
                FamilyEvidenceEdgeEntity(campaignKey = campaign, ownerId = deadChild.value, targetId = a.value, source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.FATHERS, role = FamilyEdgeRole.FATHER, observedDay = 1),
                FamilyEvidenceEdgeEntity(campaignKey = campaign, ownerId = deadChild.value, targetId = b.value, source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.MOTHERS, role = FamilyEdgeRole.MOTHER, observedDay = 1),
            ),
        )
        val preservedLover = KinshipBondReconciler.reconcile(player, 100, loverHeroes, loverRel, loverRow, withChild, emptySet(), nextCommandId = { CommandId("c-never") })
        assertTrue(preservedLover.isEmpty)

        val swornHeroes = listOf(
            HeroSnapshot(a, "A", gender = HeroGender.MALE, nativeSocial = NativeSocialSnapshot(mutableBonds = mapOf(b to setOf(BondType.SWORN_BOND)))),
            HeroSnapshot(b, "B", gender = HeroGender.FEMALE, nativeSocial = NativeSocialSnapshot(mutableBonds = mapOf(a to setOf(BondType.SWORN_BOND)))),
        )
        val swornRevoked = KinshipBondReconciler.reconcile(
            player, 100, swornHeroes,
            mapOf(pair to Relationship(pair, specialRole = SpecialRelationType.SWORN_BOND, metrics = RelationMetrics(favor = 900))),
            listOf(SpecialRelationEntity(id = 31, campaignKey = campaign, ownerId = a.value, partnerId = b.value, role = SpecialRelationType.SWORN_BOND, status = SpecialRelationStatus.ACTIVE, source = SpecialRelationSource.NATIVE, startedDay = 1)),
            withChild, emptySet(),
            nextCommandId = { CommandId("c-sworn") },
        )
        assertEquals(1, swornRevoked.commands.size)

        // T16: missing CHILDREN coverage -> UNKNOWN -> deferred.
        val unknownChild = PreparedFamilyEvidence.prepare(campaign, 100, baseSiblingEdges)
        val deferred = KinshipBondReconciler.reconcile(player, 100, loverHeroes, loverRel, loverRow, unknownChild, emptySet(), nextCommandId = { CommandId("c-never") })
        assertTrue(deferred.isEmpty)

        // T17: confirmed empty CHILDREN coverage on both parents -> ABSENT -> LOVER repaired; SPOUSE stays protected.
        val absentChild = PreparedFamilyEvidence.prepare(
            campaign, 100, baseSiblingEdges,
            coverage = listOf(
                FamilyEvidenceCoverageEntity(campaignKey = campaign, ownerId = a.value, source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.CHILDREN, status = FamilyCoverageStatus.EMPTY, observedDay = 100),
                FamilyEvidenceCoverageEntity(campaignKey = campaign, ownerId = b.value, source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.CHILDREN, status = FamilyCoverageStatus.EMPTY, observedDay = 100),
            ),
        )
        val sharedRoles = loverHeroes.map { h ->
            val other = if (h.heroId == a) b else a
            h.copy(nativeSocial = NativeSocialSnapshot(mutableBonds = mapOf(other to setOf(BondType.LOVER, BondType.SWORN_BOND))))
        }
        val oath = loverRow.single().copy(id = 31, role = SpecialRelationType.SWORN_BOND)
        for (rows in listOf(loverRow + oath, listOf(oath) + loverRow)) {
            val mixed = KinshipBondReconciler.reconcile(player, 100, sharedRoles, loverRel, rows, withChild,
                emptySet(), nextCommandId = { CommandId("only-oath") })
            assertEquals(listOf(31L), mixed.endings.map { it.id })
            val cmd = mixed.commands.single()
            assertEquals(BondType.SWORN_BOND, cmd.relation)
            assertNull(cmd.restoredLevelAToB)
            assertTrue(mixed.updatedRelationships.isEmpty())
        }
        val partial = listOf(swornHeroes.first().copy(nativeSocial = NativeSocialSnapshot(mutableBonds = emptyMap())),
            swornHeroes.last().copy(nativeSocial = null))
        assertTrue(KinshipBondReconciler.reconcile(player, 100, partial, emptyMap(), listOf(oath), withChild,
            emptySet(), nextCommandId = { error("incomplete absence") }).isEmpty)
        val old = PreparedFamilyEvidence.prepare(
            campaign, 100, baseSiblingEdges, coverage = listOf(a, b).map {
                FamilyEvidenceCoverageEntity(campaignKey = campaign, ownerId = it.value,
                    source = FamilyEvidenceSource.LIVE, slot = FamilyEvidenceSlot.CHILDREN,
                    status = FamilyCoverageStatus.EMPTY, observedDay = 1)
            },
        )
        assertEquals("UNKNOWN", old.sharedChildStatus(a.value, b.value).name)
        // Old coverage transitions alone are insufficient if today's live lists are missing.
        assertTrue(KinshipBondReconciler.reconcile(player, 101, loverHeroes, loverRel, loverRow, absentChild,
            emptySet(), nextCommandId = { error("stale evidence") }).isEmpty)
        val complete = loverHeroes.map { it.copy(nativeSocial = it.nativeSocial!!.copy(
            liveFamily = NativeFamilySnapshot(children = emptySet()),
        )) }
        val repairedLover = KinshipBondReconciler.reconcile(player, 100, complete, loverRel, loverRow, old, emptySet(), nextCommandId = { CommandId("c-lover") })
        assertEquals(1, repairedLover.commands.size)
        assertEquals(BondType.LOVER, repairedLover.commands.single().relation)

        val spouseHeroes = listOf(
            HeroSnapshot(a, "A", gender = HeroGender.MALE, nativeSocial = NativeSocialSnapshot(mutableBonds = mapOf(b to setOf(BondType.SPOUSE)))),
            HeroSnapshot(b, "B", gender = HeroGender.FEMALE, nativeSocial = NativeSocialSnapshot(mutableBonds = mapOf(a to setOf(BondType.SPOUSE)))),
        )
        val preservedSpouse = KinshipBondReconciler.reconcile(
            player, 100, spouseHeroes,
            mapOf(pair to Relationship(pair, specialRole = SpecialRelationType.SPOUSE, metrics = RelationMetrics(favor = 900))),
            listOf(SpecialRelationEntity(id = 32, campaignKey = campaign, ownerId = a.value, partnerId = b.value, role = SpecialRelationType.SPOUSE, status = SpecialRelationStatus.ACTIVE, source = SpecialRelationSource.NATIVE, startedDay = 1)),
            absentChild, emptySet(),
            nextCommandId = { CommandId("c-never") },
        )
        assertTrue(preservedSpouse.isEmpty)
    }
}
