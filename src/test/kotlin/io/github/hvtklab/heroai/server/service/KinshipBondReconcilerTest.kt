package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.command.RevokeRelationCommand
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import io.github.hvtklab.heroai.server.domain.social.model.KinshipGraph
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationSource
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationStatus
import io.github.hvtklab.heroai.server.infra.database.entity.SpecialRelationEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KinshipBondReconcilerTest {
    @Test
    fun revokesInvalidSameClanSwornBondAndPreservesMetricsAndSpouses() {
        val caoCao = HeroId("WJ10001")
        val caoRen = HeroId("WJ10031")
        val zhangJi = HeroId("WJ10273")
        val zouShi = HeroId("WJ10275")

        val heroes = listOf(
            HeroSnapshot(
                heroId = caoCao,
                name = "Cao Cao",
                gender = HeroGender.MALE,
                clanIds = listOf("GI100715:曹"),
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = mapOf(caoRen to SpecialRelationType.SWORN_BOND),
                ),
            ),
            HeroSnapshot(
                heroId = caoRen,
                name = "Cao Ren",
                gender = HeroGender.MALE,
                clanIds = listOf("GI100715:曹"),
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = mapOf(caoCao to SpecialRelationType.SWORN_BOND),
                ),
            ),
            HeroSnapshot(
                heroId = zhangJi,
                name = "Zhang Ji",
                gender = HeroGender.MALE,
                clanIds = listOf("GI105315:张"),
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = mapOf(zouShi to SpecialRelationType.SPOUSE),
                ),
            ),
            HeroSnapshot(
                heroId = zouShi,
                name = "Lady Zou",
                gender = HeroGender.FEMALE,
                // Even if both somehow shared a clan tag, SPOUSE must never be revoked.
                clanIds = listOf("GI105315:张"),
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = mapOf(zhangJi to SpecialRelationType.SPOUSE),
                ),
            ),
        )

        val caoPair = HeroPair.of(caoCao, caoRen)
        val spousePair = HeroPair.of(zhangJi, zouShi)
        val relationships = mapOf(
            caoPair to Relationship(
                pair = caoPair,
                metrics = RelationMetrics(favor = 1100, respect = 100),
                specialRole = SpecialRelationType.SWORN_BOND,
                stage = RelationStage.BROTHER,
            ),
            spousePair to Relationship(
                pair = spousePair,
                metrics = RelationMetrics(favor = 1200),
                specialRole = SpecialRelationType.SPOUSE,
                stage = RelationStage.COUPLE,
            ),
        )
        val activeRows = listOf(
            SpecialRelationEntity(
                id = 1L,
                campaignKey = "camp",
                ownerId = caoCao.value,
                partnerId = caoRen.value,
                role = SpecialRelationType.SWORN_BOND,
                status = SpecialRelationStatus.ACTIVE,
                source = SpecialRelationSource.SIMULATION,
                startedDay = 100,
            ),
            SpecialRelationEntity(
                id = 2L,
                campaignKey = "camp",
                ownerId = caoRen.value,
                partnerId = caoCao.value,
                role = SpecialRelationType.SWORN_BOND,
                status = SpecialRelationStatus.ACTIVE,
                source = SpecialRelationSource.SIMULATION,
                startedDay = 100,
            ),
            SpecialRelationEntity(
                id = 3L,
                campaignKey = "camp",
                ownerId = zhangJi.value,
                partnerId = zouShi.value,
                role = SpecialRelationType.SPOUSE,
                status = SpecialRelationStatus.ACTIVE,
                source = SpecialRelationSource.NATIVE,
                startedDay = 1,
            ),
        )

        val graph = KinshipGraph.build(heroes = heroes, relationships = relationships.values)
        var seq = 0
        val diff = KinshipBondReconciler.reconcile(
            gameDay = 200,
            heroes = heroes,
            relationships = relationships,
            activeSpecialRows = activeRows,
            kinshipGraph = graph,
            pendingBondPairs = emptySet(),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )

        // Cao Cao <-> Cao Ren sworn bond cleaned up; earned metrics preserved
        val updatedRel = diff.updatedRelationships.single()
        assertEquals(caoPair, updatedRel.pair)
        assertNull(updatedRel.specialRole)
        assertEquals(RelationStage.BEST_FRIEND, updatedRel.aToB.stage)
        assertEquals(1200, updatedRel.aToB.total)

        // Both special_relations rows ended with REVOKED_KINSHIP (not DIVORCED)
        assertEquals(2, diff.endings.size)
        assertTrue(diff.endings.all { it.endReason == SpecialRelationEndReason.REVOKED_KINSHIP })
        assertTrue(diff.endings.none { it.id == 3L })

        // RevokeRelationCommand queued for live native cleanup
        val cmd = assertIs<RevokeRelationCommand>(diff.commands.single())
        assertEquals(caoPair, cmd.pair)
        assertEquals(BondType.SWORN_BOND, cmd.relation)

        // SpecialRelationReconciler suppresses re-insertion while native still reports the stale SWORN_BOND
        val specialSync = SpecialRelationReconciler.reconcile(
            campaignKey = "camp",
            playerHeroId = HeroId("player"),
            gameDay = 201,
            heroes = heroes,
            existingRows = emptyList(),
            kinshipGraph = graph,
        )
        assertTrue(specialSync.inserts.none { it.role == SpecialRelationType.SWORN_BOND })
        assertTrue(specialSync.inserts.any { it.role == SpecialRelationType.SPOUSE && it.ownerId == zhangJi.value })

        // Pending revoke command suppresses duplicate emission on next tick
        val secondDiff = KinshipBondReconciler.reconcile(
            gameDay = 201,
            heroes = heroes,
            relationships = relationships + (caoPair to updatedRel),
            activeSpecialRows = listOf(activeRows[2]),
            kinshipGraph = graph,
            pendingBondPairs = setOf(caoPair),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        assertTrue(secondDiff.commands.isEmpty())
    }
}
