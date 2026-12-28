package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.KinshipKind
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativeSocialSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KinshipGraphTest {
    @Test
    fun classifiesExtendedBloodStepInLawAndSameClanKinship() {
        val caoCao = HeroId("WJ10001")
        val caoPi = HeroId("WJ10104")
        val caoRui = HeroId("WJ10127")
        val caoRen = HeroId("WJ10031")

        val sunJian = HeroId("WJ10038") // deceased parent bridge
        val wuFuren = HeroId("WJ11001")
        val wuGuotai = HeroId("WJ10039")
        val sunCe = HeroId("WJ10040")
        val sunQuan = HeroId("WJ10020")
        val sunCeChild = HeroId("WJ10625")
        val sunQuanChild = HeroId("WJ10517")
        val liuBei = HeroId("WJ10011")
        val sunShangxiang = HeroId("WJ10030")

        val mengHuo = HeroId("WJ10120")
        val zhurong = HeroId("WJ10124")

        val zhugeLiang = HeroId("WJ10017")
        val zhugeJin = HeroId("WJ10093")
        val zhugeZhan = HeroId("WJ10243")

        val heroes = listOf(
            HeroSnapshot(
                heroId = caoCao,
                name = "Cao Cao",
                clanIds = listOf("GI100715:曹"),
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = mapOf(caoPi to SpecialRelationType.CHILD),
                ),
            ),
            HeroSnapshot(
                heroId = caoPi,
                name = "Cao Pi",
                clanIds = listOf("GI100715:曹"),
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = mapOf(
                        caoCao to SpecialRelationType.FATHER,
                        caoRui to SpecialRelationType.CHILD,
                    ),
                ),
            ),
            HeroSnapshot(
                heroId = caoRui,
                name = "Cao Rui",
                clanIds = listOf("GI100715:曹"),
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = mapOf(caoPi to SpecialRelationType.FATHER),
                ),
            ),
            HeroSnapshot(
                heroId = caoRen,
                name = "Cao Ren",
                clanIds = listOf("GI100715:曹"),
            ),
            HeroSnapshot(
                heroId = sunCe,
                name = "Sun Ce",
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = mapOf(
                        sunJian to SpecialRelationType.FATHER,
                        wuFuren to SpecialRelationType.MOTHER,
                        sunQuan to SpecialRelationType.BROTHER,
                        sunCeChild to SpecialRelationType.CHILD,
                    ),
                ),
            ),
            HeroSnapshot(
                heroId = sunQuan,
                name = "Sun Quan",
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = mapOf(
                        sunJian to SpecialRelationType.FATHER,
                        wuFuren to SpecialRelationType.MOTHER,
                        sunCe to SpecialRelationType.BROTHER,
                        sunQuanChild to SpecialRelationType.CHILD,
                    ),
                ),
            ),
            HeroSnapshot(
                heroId = sunShangxiang,
                name = "Sun Shangxiang",
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = mapOf(
                        sunJian to SpecialRelationType.FATHER,
                        wuGuotai to SpecialRelationType.MOTHER,
                        liuBei to SpecialRelationType.SPOUSE,
                    ),
                ),
            ),
            HeroSnapshot(
                heroId = liuBei,
                name = "Liu Bei",
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = mapOf(sunShangxiang to SpecialRelationType.SPOUSE),
                ),
            ),
            HeroSnapshot(
                heroId = wuGuotai,
                name = "Wu Guotai",
                nativeSocial = NativeSocialSnapshot(
                    specialRelations = mapOf(
                        sunJian to SpecialRelationType.SPOUSE,
                        sunShangxiang to SpecialRelationType.CHILD,
                    ),
                ),
            ),
            HeroSnapshot(heroId = mengHuo, name = "Meng Huo", clanIds = listOf("GI114015:孟")),
            HeroSnapshot(heroId = zhurong, name = "Zhurong"), // different surname singleton omitted
            HeroSnapshot(heroId = zhugeLiang, name = "Zhuge Liang", clanIds = listOf("GI103115:诸葛", "GI113515:诸葛")),
            HeroSnapshot(heroId = zhugeJin, name = "Zhuge Jin", clanIds = listOf("GI103115:诸葛")),
            HeroSnapshot(heroId = zhugeZhan, name = "Zhuge Zhan", clanIds = listOf("GI113515:诸葛")),
        )

        val persistedEdges = listOf(
            // Deceased Sun Jian <-> Wu Guotai spouse edge persisted from earlier ticks
            DirectedKinshipEdge(wuGuotai, sunJian, SpecialRelationType.SPOUSE),
        )

        val graph = KinshipGraph.build(heroes = heroes, persistedEdges = persistedEdges)

        // Direct blood
        assertTrue(graph.areDirectBlood(caoCao, caoPi))
        assertNull(graph.classifyExtended(caoCao, caoPi))

        // Grandparent <-> Grandchild (vertical 2-hop)
        assertEquals(KinshipKind.GRANDPARENT, graph.classifyExtended(viewer = caoRui, partner = caoCao))
        assertEquals(KinshipKind.GRANDCHILD, graph.classifyExtended(viewer = caoCao, partner = caoRui))
        assertTrue(graph.areKinOrSameClan(caoCao, caoRui))

        // Same-clan same-surname (Cao Cao <-> Cao Ren)
        assertEquals(KinshipKind.CLANMATE, graph.classifyExtended(viewer = caoCao, partner = caoRen))
        assertTrue(graph.areKinOrSameClan(caoCao, caoRen))

        // Step-parent <-> Step-child via deceased Sun Jian (Sun Ce <-> Wu Guotai)
        assertEquals(KinshipKind.STEP_PARENT, graph.classifyExtended(viewer = sunCe, partner = wuGuotai))
        assertEquals(KinshipKind.STEP_CHILD, graph.classifyExtended(viewer = wuGuotai, partner = sunCe))
        assertTrue(graph.areKinOrSameClan(sunCe, wuGuotai))

        // Uncle <-> Nephew/Niece & First Cousins
        assertEquals(KinshipKind.UNCLE_AUNT, graph.classifyExtended(viewer = sunQuanChild, partner = sunCe))
        assertEquals(KinshipKind.NEPHEW_NIECE, graph.classifyExtended(viewer = sunCe, partner = sunQuanChild))
        assertEquals(KinshipKind.FIRST_COUSIN, graph.classifyExtended(viewer = sunCeChild, partner = sunQuanChild))

        // Parent-in-law <-> Child-in-law (Liu Bei <-> Wu Guotai via Sun Shangxiang)
        assertEquals(KinshipKind.PARENT_IN_LAW, graph.classifyExtended(viewer = liuBei, partner = wuGuotai))
        assertEquals(KinshipKind.CHILD_IN_LAW, graph.classifyExtended(viewer = wuGuotai, partner = liuBei))

        // Multi-clan Zhuge Liang links to both Langya and Nanyang Zhuge members
        assertEquals(KinshipKind.CLANMATE, graph.classifyExtended(zhugeLiang, zhugeJin))
        assertEquals(KinshipKind.CLANMATE, graph.classifyExtended(zhugeLiang, zhugeZhan))

        // Different-surname Meng Huo <-> Zhurong are NOT blocked as clanmates
        assertFalse(graph.areKinOrSameClan(mengHuo, zhurong))
        assertNull(graph.classifyExtended(mengHuo, zhurong))
    }
}
