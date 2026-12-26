package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.command.PromptPlayerChoiceCommand
import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.hero.HeroStats
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.SocialInteractionResolver
import io.github.hvtklab.heroai.server.domain.social.model.CompatibilityScores
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.settings.ConflictLevel
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlayerProposalSettingsTest {
    private val city = CityId("city_lujiang")
    private val faction = FactionId("faction_sun")
    private val stats = HeroStats(85, 85, 85, 85, 90)
    private val date = GameDate(195, 6, 1)

    private fun hero(id: String, name: String, gender: HeroGender, age: Int = 25) = HeroSnapshot(
        heroId = HeroId(id),
        name = name,
        factionId = faction,
        cityId = city,
        stats = stats,
        gender = gender,
        age = age,
    )

    private fun pairRel(a: HeroId, b: HeroId, points: Int): Pair<HeroPair, Relationship> {
        val pair = HeroPair.of(a, b)
        val stance = DirectionalStance(metrics = RelationMetrics(favor = points))
        return pair to Relationship(
            pair = pair,
            aToB = stance,
            bToA = stance,
            compatibility = CompatibilityScores(social = 40),
            lastInteractionDay = 100,
        )
    }

    @Test
    fun disablingPlayerSwornProposalsBlocksPlayerPromptsWhileKeepingNpcOathsActive() {
        val player = hero("hero_player", "Player", HeroGender.MALE)
        val npcFriend = hero("hero_friend", "Zhou Yu", HeroGender.MALE)
        val npcA = hero("hero_a", "Taishi Ci", HeroGender.MALE)
        val npcB = hero("hero_b", "Gan Ning", HeroGender.MALE)

        val event = DayTickEvent(date = date, heroes = listOf(player, npcFriend, npcA, npcB))
        val rels = mapOf(
            pairRel(player.heroId, npcFriend.heroId, 1400),
            pairRel(npcA.heroId, npcB.heroId, 1400),
        )

        val processor = MonthlyMajorEventsProcessor(
            random = Random(42),
            settings = SocialSettings(allowPlayerSwornProposals = false, allowPlayerRomanceProposals = true),
        )
        val result = processor.process(event, rels, player.heroId, playerBondsSynced = true)

        assertTrue(result.commands.none { it is PromptPlayerChoiceCommand })
        val swornCommands = result.commands.filterIsInstance<SetRelationCommand>()
        assertEquals(1, swornCommands.size)
        assertEquals(BondType.SWORN_BOND, swornCommands.single().relation)
        assertEquals(HeroPair.of(npcA.heroId, npcB.heroId), swornCommands.single().pair)
    }

    @Test
    fun disablingPlayerRomanceProposalsBlocksPlayerConfessAndRivalPromptsWhileKeepingNpcRomanceActive() {
        val player = hero("hero_player", "Player", HeroGender.MALE)
        val crush = hero("hero_crush", "Da Qiao", HeroGender.FEMALE)
        val suitor = hero("hero_suitor", "Sun Ce", HeroGender.MALE)

        val event = DayTickEvent(date = date, heroes = listOf(player, crush, suitor))
        val rels = mapOf(
            pairRel(player.heroId, crush.heroId, 1400),
            pairRel(suitor.heroId, crush.heroId, 1400),
        )

        val processor = MonthlyMajorEventsProcessor(
            random = Random(42),
            settings = SocialSettings(allowPlayerSwornProposals = true, allowPlayerRomanceProposals = false),
        )
        val result = processor.process(
            event = event,
            existingRelationships = rels,
            playerHeroId = player.heroId,
            playerBondsSynced = true,
            markedCrushes = setOf(crush.heroId),
        )

        // Player gets neither confession/marriage prompt nor love-rival prompt (nor sworn since crush is marked).
        assertTrue(result.commands.none { it is PromptPlayerChoiceCommand })
        // Meanwhile NPC <-> NPC romance between suitor and crush still resolves normally.
        val romanceCommands = result.commands.filterIsInstance<SetRelationCommand>()
        assertEquals(1, romanceCommands.size)
        assertEquals(HeroPair.of(suitor.heroId, crush.heroId), romanceCommands.single().pair)
        assertTrue(romanceCommands.single().relation == BondType.LOVER || romanceCommands.single().relation == BondType.SPOUSE)
    }

    @Test
    fun disablingNpcMilestoneNotificationsSuppressesBannersWhileKeepingBondsAndJournalMemories() {
        val player = hero("hero_player", "Player", HeroGender.MALE)
        val npcA = hero("hero_a", "Taishi Ci", HeroGender.MALE)
        val npcB = hero("hero_b", "Gan Ning", HeroGender.MALE)
        val npcC = hero("hero_c", "Da Qiao", HeroGender.FEMALE)
        val npcD = hero("hero_d", "Sun Ce", HeroGender.MALE)

        val event = DayTickEvent(date = date, heroes = listOf(player, npcA, npcB, npcC, npcD))
        val rels = mapOf(
            pairRel(npcA.heroId, npcB.heroId, 1400),
            pairRel(npcC.heroId, npcD.heroId, 1400),
        )

        val processor = MonthlyMajorEventsProcessor(
            random = Random(42),
            settings = SocialSettings(showNpcMilestoneNotifications = false),
        )
        val result = processor.process(event, rels, player.heroId, playerBondsSynced = true)

        assertEquals(2, result.commands.filterIsInstance<SetRelationCommand>().size)
        assertTrue(result.commands.none { it is ShowNotificationCommand })
        assertEquals(2, result.memories.size)
    }

    @Test
    fun conflictLevelNoneProducesZeroArgueChanceEvenForLowCompatHostilePairs() {
        val heroA = hero("hero_a", "Sun Ce", HeroGender.MALE)
        val heroB = hero("hero_b", "Huang Zu", HeroGender.MALE)
        val (_, hostileRel) = pairRel(heroA.heroId, heroB.heroId, -950)

        val resolver = SocialInteractionResolver(
            random = Random(1),
            nextCommandId = { CommandId("cmd-1") },
            conflictLevel = ConflictLevel.NONE,
        )
        assertEquals(0, resolver.computeArgueChance(heroA, heroB, hostileRel, totalCompat = -40))
    }
}
