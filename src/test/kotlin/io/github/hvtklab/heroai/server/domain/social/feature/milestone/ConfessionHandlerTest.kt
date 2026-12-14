package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.bridge.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.bridge.event.DayTickEvent
import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.bridge.event.HeroStats
import io.github.hvtklab.heroai.contract.common.GameDate
import io.github.hvtklab.heroai.contract.common.HeroGender
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.FactionId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityCalculator
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class ConfessionHandlerTest {
    @Test
    fun closeFriendWithHighPointsAndMidCompatCanStillConfess() {
        var seq = 0
        val processor = MonthlyMajorEventsProcessor(
            random = Random(1),
            nextCommandId = { CommandId("cmd-${++seq}") },
        )
        val faction = FactionId("wu")
        val suitor = HeroSnapshot(
            heroId = HeroId("hero_suitor_mid"),
            name = "Suitor",
            factionId = faction,
            gender = HeroGender.MALE,
            age = 24,
            stats = HeroStats(charm = 90),
            traits = listOf("LikeWine"),
        )
        val target = HeroSnapshot(
            heroId = HeroId("hero_target_mid"),
            name = "Target",
            factionId = faction,
            gender = HeroGender.FEMALE,
            age = 22,
            stats = HeroStats(charm = 90),
            traits = listOf("LikeWine"),
        )
        val pair = HeroPair.of(suitor.heroId, target.heroId)
        val baseCompat = CompatibilityCalculator.evaluate(suitor, target).score
        val dynamicSocial = (16 - baseCompat).coerceIn(-10, 6)
        val result = processor.process(
            event = DayTickEvent(GameDate(193, 4, 1), listOf(suitor, target)),
            existingRelationships = mapOf(
                pair to Relationship(
                    pair = pair,
                    type = HeroRelationType.CLOSE_FRIEND,
                    metrics = RelationMetrics(favor = 1100),
                    compatibility = DynamicCompatibility(social = dynamicSocial),
                ),
            ),
            playerHeroId = null,
        )

        val updated = result.updatedRelationships.single()
        assertEquals(HeroRelationType.LOVER, updated.type)
        val setCmd = result.commands.filterIsInstance<SetRelationCommand>().single()
        assertEquals(HeroRelationType.LOVER, setCmd.relationType)
    }
}
