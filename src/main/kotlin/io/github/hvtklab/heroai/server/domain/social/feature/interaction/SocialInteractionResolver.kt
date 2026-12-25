package io.github.hvtklab.heroai.server.domain.social.feature.interaction

import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.NotificationImportance
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.server.domain.social.model.RelationType
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.i18n.TextParam
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.memory.journalDetail
import io.github.hvtklab.heroai.server.domain.social.compatibility.addSocial
import io.github.hvtklab.heroai.server.domain.social.compatibility.PairCompatibility
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.JournalMessages
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.settings.ConflictLevel
import kotlin.math.roundToInt
import kotlin.random.Random

internal class SocialInteractionResolver(
    private val random: Random,
    private val nextCommandId: () -> CommandId,
    private val conflictLevel: ConflictLevel,
) {
    /**
     * Computes the final conflict probability percentage in `[5, 50]`.
     *
     * Complexity: Time `O(T_a + T_b)`, Space `O(T_a + T_b)` due to trait normalization.
     */
    fun computeArgueChance(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        relationship: Relationship,
        totalCompat: Int,
    ): Int {
        val base = baseArgueChance(totalCompat)
        val relationMod = relationArgueModifier(relationship.type, maxOf(relationship.metrics.total, 0))
        val traitMod = traitArgueModifier(heroA) + traitArgueModifier(heroB)
        val multiplier = conflictLevel.multiplier
        val scaled = ((base + relationMod + traitMod) * multiplier).roundToInt()
        return scaled.coerceIn(MIN_ARGUE_CHANCE_PERCENT, MAX_ARGUE_CHANCE_PERCENT)
    }

    fun resolve(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        relationship: Relationship,
        compatibility: PairCompatibility,
        gameDay: Int,
        playerHeroId: HeroId?,
    ): SocialInteractionOutcome {
        val argueChance = computeArgueChance(heroA, heroB, relationship, compatibility.total)
        val involvesPlayer = playerHeroId != null && (heroA.heroId == playerHeroId || heroB.heroId == playerHeroId)
        val partner = if (heroA.heroId == playerHeroId) heroB else heroA

        return if (random.nextInt(100) < argueChance) {
            buildConflictOutcome(heroA, heroB, relationship, compatibility.total, argueChance, gameDay, involvesPlayer, partner)
        } else {
            buildHarmonyOutcome(heroA, heroB, relationship, compatibility.total, gameDay, involvesPlayer, partner)
        }
    }

    private fun buildConflictOutcome(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        relationship: Relationship,
        totalCompat: Int,
        argueChance: Int,
        gameDay: Int,
        involvesPlayer: Boolean,
        partner: HeroSnapshot,
    ): SocialInteractionOutcome {
        val floor = if (relationship.metrics.favor < 0 || relationship.type == RelationType.HOSTILE) {
            minOf(MIN_NEGATIVE_FAVOR, relationship.metrics.favor)
        } else {
            0
        }
        val updatedFavor = (relationship.metrics.favor + ARGUE_FAVOR_DELTA).coerceAtLeast(floor)
        val appliedFavorDelta = updatedFavor - relationship.metrics.favor
        val delta = RelationMetrics(favor = appliedFavorDelta)
        val updatedMetrics = relationship.metrics.copy(
            favor = updatedFavor,
        )
        val updatedCompat = relationship.compatibility.addSocial(ARGUE_SOCIAL_COMPAT_DELTA)
        val updated = FriendshipStages.updateStage(
            relationship.copy(
                metrics = updatedMetrics,
                compatibility = updatedCompat,
                lastInteractionDay = gameDay,
            ),
        )

        val commands = mutableListOf<ServerCommand>()
        FriendshipStages.transitionCommand(relationship, updated, nextCommandId)?.let { commands += it }
        if (involvesPlayer) {
            if (appliedFavorDelta != 0) {
                commands += AdjustRelationMetricsCommand(
                    commandId = nextCommandId(),
                    pair = relationship.pair,
                    delta = delta,
                )
            }
            commands += ShowNotificationCommand(
                commandId = nextCommandId(),
                title = LocalizedText(
                    templateKey = "social.conflict.title",
                    fallbackText = "Disagreement",
                ),
                message = LocalizedText(
                    templateKey = "social.conflict.body",
                    params = mapOf(
                        "hero" to HeroParam(partner.heroId, partner.name),
                        "delta" to TextParam(appliedFavorDelta.toString()),
                    ),
                    fallbackText = "${partner.name} visited and had a disagreement ($appliedFavorDelta).",
                ),
                importance = NotificationImportance.LOW,
                subjectHeroId = partner.heroId,
            )
        }

        val cityId = heroA.cityId ?: heroB.cityId
        return SocialInteractionOutcome(
            updated = updated,
            delta = delta,
            kind = SocialInteractionKind.CONFLICT,
            memoryCategory = MemoryCategory.CONFLICT,
            memoryContent = JournalMessages.conflict(
                first = HeroParam(heroA.heroId, heroA.name),
                second = HeroParam(heroB.heroId, heroB.name),
                favorDelta = appliedFavorDelta,
            ),
            cityId = cityId,
            commands = commands,
            primaryReasonCode = MemoryReasonCode.SOCIAL_CONFLICT,
            reasonDetails = listOfNotNull(
                journalDetail("COMPAT", totalCompat),
                journalDetail("CHANCE", "$argueChance%"),
                journalDetail("FAVOR", appliedFavorDelta),
                if (updated.type != relationship.type) journalDetail("STAGE", updated.type.name) else null,
                cityId?.let { journalDetail("CITY", it.value) },
            ),
        )
    }

    private fun buildHarmonyOutcome(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        relationship: Relationship,
        totalCompat: Int,
        gameDay: Int,
        involvesPlayer: Boolean,
        partner: HeroSnapshot,
    ): SocialInteractionOutcome {
        var gain = random.nextInt(MIN_BASE_HARMONY_GAIN, MAX_BASE_HARMONY_GAIN_EXCLUSIVE) +
            (totalCompat / 4).coerceIn(-10, 15)
        if (relationship.type == RelationType.BELOVED || relationship.type == RelationType.LOVER) {
            gain = (gain * COURTING_GAIN_MULTIPLIER).roundToInt()
        }
        gain = maxOf(MIN_FINAL_HARMONY_GAIN, gain)

        val delta = RelationMetrics(favor = gain)
        val updatedMetrics = relationship.metrics.copy(
            favor = relationship.metrics.favor + gain,
        )
        val updatedCompat = if (totalCompat >= 0) {
            relationship.compatibility.addSocial(HARMONY_SOCIAL_COMPAT_DELTA)
        } else {
            relationship.compatibility
        }
        val updated = FriendshipStages.updateStage(
            relationship.copy(
                metrics = updatedMetrics,
                compatibility = updatedCompat,
                lastInteractionDay = gameDay,
            ),
        )

        val commands = mutableListOf<ServerCommand>()
        FriendshipStages.transitionCommand(relationship, updated, nextCommandId)?.let { commands += it }
        if (involvesPlayer) {
            commands += AdjustRelationMetricsCommand(
                commandId = nextCommandId(),
                pair = relationship.pair,
                delta = delta,
            )
            commands += ShowNotificationCommand(
                commandId = nextCommandId(),
                title = LocalizedText(
                    templateKey = "social.harmony.title",
                    fallbackText = "Friendly Visit",
                ),
                message = LocalizedText(
                    templateKey = "social.harmony.body",
                    params = mapOf(
                        "hero" to HeroParam(partner.heroId, partner.name),
                        "delta" to TextParam("+$gain"),
                    ),
                    fallbackText = "${partner.name} visited and grew closer (+$gain).",
                ),
                importance = NotificationImportance.DEFAULT,
                subjectHeroId = partner.heroId,
            )
        }

        val cityId = heroA.cityId ?: heroB.cityId
        return SocialInteractionOutcome(
            updated = updated,
            delta = delta,
            kind = SocialInteractionKind.HARMONY,
            memoryCategory = MemoryCategory.SOCIAL,
            memoryContent = JournalMessages.harmony(
                first = HeroParam(heroA.heroId, heroA.name),
                second = HeroParam(heroB.heroId, heroB.name),
                favorDelta = gain,
            ),
            cityId = cityId,
            commands = commands,
            primaryReasonCode = MemoryReasonCode.SOCIAL_INTERACTION,
            reasonDetails = listOfNotNull(
                journalDetail("COMPAT", totalCompat),
                journalDetail("FAVOR", "+$gain"),
                if (updated.type != relationship.type) journalDetail("STAGE", updated.type.name) else null,
                cityId?.let { journalDetail("CITY", it.value) },
            ),
        )
    }

    private fun baseArgueChance(totalCompat: Int): Int = when {
        totalCompat >= 25 -> 5
        totalCompat >= 10 -> 8
        totalCompat >= -4 -> 12
        else -> 16 + (-totalCompat - 5) * 2
    }

    private fun relationArgueModifier(relationType: RelationType, points: Int): Int = when (relationType) {
        RelationType.SWORN_BOND,
        RelationType.SPOUSE,
        RelationType.FATHER,
        RelationType.MOTHER,
        RelationType.CHILDREN,
        RelationType.BROTHER,
        RelationType.SISTER,
        -> -3

        RelationType.BELOVED,
        RelationType.LOVER,
        RelationType.FRIEND,
        -> -(points / 250)

        RelationType.HOSTILE -> 15
        RelationType.ACQUAINTED,
        RelationType.STRANGER,
        -> 0
    }

    /**
     * Complexity: Time `O(T)`, Space `O(T)` where `T = hero.traits.size`.
     */
    private fun traitArgueModifier(hero: HeroSnapshot): Int {
        val normalized = hero.traits.map { it.trim().lowercase() }
        var mod = 0
        if (normalized.any { it in hotTemperedTraits }) mod += HOT_TEMPERED_ARGUE_MODIFIER
        if (normalized.any { it in calmTraits }) mod += CALM_ARGUE_MODIFIER
        return mod
    }

    companion object {
        const val MIN_ARGUE_CHANCE_PERCENT = 5
        const val MAX_ARGUE_CHANCE_PERCENT = 50
        const val HOT_TEMPERED_ARGUE_MODIFIER = 4
        const val CALM_ARGUE_MODIFIER = -2
        const val ARGUE_FAVOR_DELTA = -15
        const val MIN_NEGATIVE_FAVOR = -900
        const val ARGUE_SOCIAL_COMPAT_DELTA = -2

        const val MIN_BASE_HARMONY_GAIN = 15
        const val MAX_BASE_HARMONY_GAIN_EXCLUSIVE = 36
        const val COURTING_GAIN_MULTIPLIER = 1.35
        const val MIN_FINAL_HARMONY_GAIN = 6
        const val HARMONY_SOCIAL_COMPAT_DELTA = 1

        private val hotTemperedTraits: Set<String> = setOf(
            "proud",
            "hottempered",
            "arrogant",
            "reckless",
        )

        private val calmTraits: Set<String> = setOf(
            "calm",
            "humble",
            "gentle",
            "wise",
        )
    }
}
