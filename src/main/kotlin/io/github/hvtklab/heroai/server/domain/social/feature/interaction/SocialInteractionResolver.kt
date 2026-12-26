package io.github.hvtklab.heroai.server.domain.social.feature.interaction

import io.github.hvtklab.heroai.contract.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.command.NotificationImportance
import io.github.hvtklab.heroai.contract.command.ServerCommand
import io.github.hvtklab.heroai.contract.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.i18n.TextParam
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationPath
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.memory.MemoryReasonCode
import io.github.hvtklab.heroai.server.domain.memory.journalDetail
import io.github.hvtklab.heroai.server.domain.social.compatibility.PairCompatibility
import io.github.hvtklab.heroai.server.domain.social.compatibility.addSocial
import io.github.hvtklab.heroai.server.domain.social.model.FriendshipStages
import io.github.hvtklab.heroai.server.domain.social.model.JournalMessages
import io.github.hvtklab.heroai.server.domain.social.model.NativeSocialRules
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
        if (conflictLevel == ConflictLevel.NONE) return 0
        val base = baseArgueChance(totalCompat)
        val relationMod = relationArgueModifier(relationship)
        val traitMod = traitArgueModifier(heroA) + traitArgueModifier(heroB)
        val multiplier = conflictLevel.multiplier
        val scaled = ((base + relationMod + traitMod) * multiplier).roundToInt()
        val maxCap = maxArgueChancePercent(relationship)
        return scaled.coerceIn(MIN_ARGUE_CHANCE_PERCENT, maxCap)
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
            buildConflictOutcome(
                heroA = heroA,
                heroB = heroB,
                relationship = relationship,
                totalCompat = compatibility.total,
                argueChance = argueChance,
                gameDay = gameDay,
                involvesPlayer = involvesPlayer,
                partner = partner,
            )
        } else {
            buildHarmonyOutcome(
                heroA = heroA,
                heroB = heroB,
                relationship = relationship,
                compatibility = compatibility,
                gameDay = gameDay,
                involvesPlayer = involvesPlayer,
                partner = partner,
            )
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
        val updatedCompat = relationship.compatibility.addSocial(ARGUE_SOCIAL_COMPAT_DELTA)
        val canonicalA = if (heroA.heroId == relationship.pair.heroA) heroA else heroB
        val canonicalB = if (heroA.heroId == relationship.pair.heroA) heroB else heroA

        if (involvesPlayer) {
            val floor = if (relationship.metrics.favor < 0 || relationship.isHostile) {
                minOf(MIN_NEGATIVE_FAVOR, relationship.metrics.favor)
            } else {
                0
            }
            val updatedFavor = (relationship.metrics.favor + ARGUE_FAVOR_DELTA).coerceAtLeast(floor)
            val appliedFavorDelta = updatedFavor - relationship.metrics.favor
            val delta = RelationMetrics(favor = appliedFavorDelta)
            val updatedMetrics = relationship.metrics.copy(favor = updatedFavor)
            val updated = FriendshipStages.updateStage(
                relationship.withBothStances(updatedMetrics).copy(
                    compatibility = updatedCompat,
                    lastInteractionDay = gameDay,
                ),
                canonicalA,
                canonicalB,
            )

            val commands = mutableListOf<ServerCommand>()
            FriendshipStages.transitionCommand(relationship, updated, nextCommandId)?.let { commands += it }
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

            val prevLevel = relationship.aToB.level
            val nextLevel = updated.aToB.level
            val escalated = nextLevel.tier < 0 && nextLevel.tier < prevLevel.tier
            val cityId = heroA.cityId ?: heroB.cityId
            return SocialInteractionOutcome(
                updated = updated,
                delta = delta,
                kind = SocialInteractionKind.CONFLICT,
                memoryCategory = MemoryCategory.CONFLICT,
                memoryContent = if (escalated) {
                    JournalMessages.hostilityEscalated(
                        actor = HeroParam(partner.heroId, partner.name),
                        target = HeroParam(if (partner.heroId == heroA.heroId) heroB.heroId else heroA.heroId, if (partner.heroId == heroA.heroId) heroB.name else heroA.name),
                        level = nextLevel,
                        favorDelta = appliedFavorDelta,
                    )
                } else {
                    JournalMessages.conflict(
                        first = HeroParam(heroA.heroId, heroA.name),
                        second = HeroParam(heroB.heroId, heroB.name),
                        favorDelta = appliedFavorDelta,
                    )
                },
                cityId = cityId,
                commands = commands,
                primaryReasonCode = if (escalated) MemoryReasonCode.HOSTILITY_ESCALATED else MemoryReasonCode.SOCIAL_CONFLICT,
                reasonDetails = listOfNotNull(
                    journalDetail("COMPAT", totalCompat),
                    journalDetail("CHANCE", "$argueChance%"),
                    journalDetail("FAVOR", appliedFavorDelta),
                    if (nextLevel != prevLevel) journalDetail("STAGE", nextLevel.name) else null,
                    cityId?.let { journalDetail("CITY", it.value) },
                ),
            )
        }

        // NPC <-> NPC directional conflict: each side scales favor loss by own temperament and can fall below 0.
        val lossA = NativeSocialRules.computeConflictFavorDelta(canonicalA, ARGUE_FAVOR_DELTA)
        val lossB = NativeSocialRules.computeConflictFavorDelta(canonicalB, ARGUE_FAVOR_DELTA)
        val transA = NativeSocialRules.applyMetricDelta(
            stance = relationship.aToB,
            delta = RelationMetrics(favor = lossA),
            owner = canonicalA,
            target = canonicalB,
            specialRole = relationship.specialRole,
        )
        val transB = NativeSocialRules.applyMetricDelta(
            stance = relationship.bToA,
            delta = RelationMetrics(favor = lossB),
            owner = canonicalB,
            target = canonicalA,
            specialRole = relationship.specialRole,
        )
        val updated = relationship.copy(
            aToB = transA.updated,
            bToA = transB.updated,
            compatibility = updatedCompat,
            lastInteractionDay = gameDay,
        )
        val commands = mutableListOf<ServerCommand>()
        FriendshipStages.transitionCommand(relationship, updated, nextCommandId)?.let { commands += it }

        val escalatedSide = when {
            transA.hostilityEscalated && (!transB.hostilityEscalated || transA.updatedLevel.tier <= transB.updatedLevel.tier) ->
                Triple(canonicalA, canonicalB, transA)
            transB.hostilityEscalated -> Triple(canonicalB, canonicalA, transB)
            else -> null
        }
        val stageDetail = escalatedSide?.third?.updatedLevel
            ?: transA.updatedLevel.takeIf { it != transA.previousLevel }
            ?: transB.updatedLevel.takeIf { it != transB.previousLevel }

        val cityId = heroA.cityId ?: heroB.cityId
        val content = if (escalatedSide != null) {
            val (actor, target, trans) = escalatedSide
            JournalMessages.hostilityEscalated(
                actor = HeroParam(actor.heroId, actor.name),
                target = HeroParam(target.heroId, target.name),
                level = trans.updatedLevel,
                favorDelta = trans.appliedDelta.favor,
            )
        } else {
            contextualConflictMessage(
                heroA = heroA,
                heroB = heroB,
                relationship = relationship,
                totalCompat = totalCompat,
                favorDelta = transA.appliedDelta.favor,
            )
        }

        return SocialInteractionOutcome(
            updated = updated,
            delta = transA.appliedDelta,
            kind = SocialInteractionKind.CONFLICT,
            memoryCategory = MemoryCategory.CONFLICT,
            memoryContent = content,
            cityId = cityId,
            commands = commands,
            primaryReasonCode = if (escalatedSide != null) MemoryReasonCode.HOSTILITY_ESCALATED else MemoryReasonCode.SOCIAL_CONFLICT,
            reasonDetails = listOfNotNull(
                journalDetail("COMPAT", totalCompat),
                journalDetail("CHANCE", "$argueChance%"),
                journalDetail("FAVOR", transA.appliedDelta.favor),
                if (transB.appliedDelta.favor != transA.appliedDelta.favor) {
                    journalDetail("REVERSE_FAVOR", transB.appliedDelta.favor)
                } else null,
                stageDetail?.let { journalDetail("STAGE", it.name) },
                cityId?.let { journalDetail("CITY", it.value) },
            ),
        )
    }

    private fun buildHarmonyOutcome(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        relationship: Relationship,
        compatibility: PairCompatibility,
        gameDay: Int,
        involvesPlayer: Boolean,
        partner: HeroSnapshot,
    ): SocialInteractionOutcome {
        val totalCompat = compatibility.total
        var baseGain = random.nextInt(MIN_BASE_HARMONY_GAIN, MAX_BASE_HARMONY_GAIN_EXCLUSIVE) +
            (totalCompat / 4).coerceIn(-10, 15)
        if (involvesPlayer &&
            (relationship.specialRole == SpecialRelationType.BELOVED ||
                relationship.specialRole == SpecialRelationType.LOVER)
        ) {
            baseGain = (baseGain * COURTING_GAIN_MULTIPLIER).roundToInt()
        }
        baseGain = maxOf(MIN_FINAL_HARMONY_GAIN, baseGain)

        val updatedCompat = if (totalCompat >= 0) {
            relationship.compatibility.addSocial(HARMONY_SOCIAL_COMPAT_DELTA)
        } else {
            relationship.compatibility
        }

        val canonicalA = if (heroA.heroId == relationship.pair.heroA) heroA else heroB
        val canonicalB = if (heroA.heroId == relationship.pair.heroA) heroB else heroA

        if (involvesPlayer) {
            val delta = RelationMetrics(favor = baseGain)
            val updatedMetrics = relationship.metrics.copy(favor = relationship.metrics.favor + baseGain)
            val updated = FriendshipStages.updateStage(
                relationship.withBothStances(updatedMetrics).copy(
                    compatibility = updatedCompat,
                    lastInteractionDay = gameDay,
                ),
                canonicalA,
                canonicalB,
            )
            val commands = mutableListOf<ServerCommand>()
            FriendshipStages.transitionCommand(relationship, updated, nextCommandId)?.let { commands += it }
            commands += AdjustRelationMetricsCommand(
                commandId = nextCommandId(),
                pair = relationship.pair,
                delta = delta,
            )
            commands += ShowNotificationCommand(
                commandId = nextCommandId(),
                title = LocalizedText(
                    templateKey = "social.harmony.title",
                    fallbackText = "Social Visit",
                ),
                message = LocalizedText(
                    templateKey = "social.harmony.body",
                    params = mapOf(
                        "hero" to HeroParam(partner.heroId, partner.name),
                        "delta" to TextParam(baseGain.toString()),
                    ),
                    fallbackText = "${partner.name} visited and had a pleasant conversation (+$baseGain).",
                ),
                importance = NotificationImportance.LOW,
                subjectHeroId = partner.heroId,
            )

            val prevLevel = relationship.aToB.level
            val nextLevel = updated.aToB.level
            val cityId = heroA.cityId ?: heroB.cityId
            return SocialInteractionOutcome(
                updated = updated,
                delta = delta,
                kind = SocialInteractionKind.HARMONY,
                memoryCategory = MemoryCategory.SOCIAL,
                memoryContent = JournalMessages.harmony(
                    first = HeroParam(heroA.heroId, heroA.name),
                    second = HeroParam(heroB.heroId, heroB.name),
                    favorDelta = baseGain,
                ),
                cityId = cityId,
                commands = commands,
                primaryReasonCode = MemoryReasonCode.SOCIAL_INTERACTION,
                reasonDetails = listOfNotNull(
                    journalDetail("COMPAT", totalCompat),
                    journalDetail("FAVOR", "+$baseGain"),
                    if (nextLevel != prevLevel) journalDetail("STAGE", nextLevel.name) else null,
                    cityId?.let { journalDetail("CITY", it.value) },
                ),
            )
        }

        // NPC <-> NPC directional 4-metric harmony with trait caps, diminishing returns, hysteresis, and Sincere bonus.
        val deltaA = NativeSocialRules.computeContextualHarmonyDelta(
            actor = canonicalA,
            target = canonicalB,
            currentStance = relationship.aToB,
            specialRole = relationship.specialRole,
            baseFavorGain = baseGain,
            baseCompat = compatibility.base.score,
        )
        val deltaB = NativeSocialRules.computeContextualHarmonyDelta(
            actor = canonicalB,
            target = canonicalA,
            currentStance = relationship.bToA,
            specialRole = relationship.specialRole,
            baseFavorGain = baseGain,
            baseCompat = compatibility.base.score,
        )
        val transA = NativeSocialRules.applyMetricDelta(
            stance = relationship.aToB,
            delta = deltaA,
            owner = canonicalA,
            target = canonicalB,
            specialRole = relationship.specialRole,
        )
        val transB = NativeSocialRules.applyMetricDelta(
            stance = relationship.bToA,
            delta = deltaB,
            owner = canonicalB,
            target = canonicalA,
            specialRole = relationship.specialRole,
        )
        val updated = relationship.copy(
            aToB = transA.updated,
            bToA = transB.updated,
            compatibility = updatedCompat,
            lastInteractionDay = gameDay,
        )
        val commands = mutableListOf<ServerCommand>()
        FriendshipStages.transitionCommand(relationship, updated, nextCommandId)?.let { commands += it }

        val promotedSide = when {
            transA.promotedStage != null -> Triple(canonicalA, canonicalB, transA)
            transB.promotedStage != null -> Triple(canonicalB, canonicalA, transB)
            else -> null
        }
        val reconciledSide = when {
            transA.hostilityEased -> Triple(canonicalA, canonicalB, transA)
            transB.hostilityEased -> Triple(canonicalB, canonicalA, transB)
            else -> null
        }

        val (primaryReason, content, stageDetail) = when {
            promotedSide != null -> {
                val (actor, target, trans) = promotedSide
                Triple(
                    MemoryReasonCode.FRIENDSHIP_PROMOTED,
                    JournalMessages.friendshipPromoted(
                        actor = HeroParam(actor.heroId, actor.name),
                        target = HeroParam(target.heroId, target.name),
                        level = trans.updatedLevel,
                    ),
                    trans.updatedLevel,
                )
            }

            reconciledSide != null -> {
                val (actor, target, trans) = reconciledSide
                Triple(
                    MemoryReasonCode.HOSTILITY_EASED,
                    JournalMessages.reconciliation(
                        actor = HeroParam(actor.heroId, actor.name),
                        target = HeroParam(target.heroId, target.name),
                        level = trans.updatedLevel,
                    ),
                    trans.updatedLevel,
                )
            }

            else -> {
                val levelChanged = transA.updatedLevel.takeIf { it != transA.previousLevel }
                    ?: transB.updatedLevel.takeIf { it != transB.previousLevel }
                Triple(
                    MemoryReasonCode.SOCIAL_INTERACTION,
                    contextualHarmonyMessage(
                        heroA = heroA,
                        heroB = heroB,
                        relationship = relationship,
                        favorDelta = transA.appliedDelta.total,
                    ),
                    levelChanged,
                )
            }
        }

        val cityId = heroA.cityId ?: heroB.cityId
        return SocialInteractionOutcome(
            updated = updated,
            delta = transA.appliedDelta,
            kind = SocialInteractionKind.HARMONY,
            memoryCategory = MemoryCategory.SOCIAL,
            memoryContent = content,
            cityId = cityId,
            commands = commands,
            primaryReasonCode = primaryReason,
            reasonDetails = listOfNotNull(
                journalDetail("COMPAT", totalCompat),
                if (transA.appliedDelta.favor != 0) journalDetail("FAVOR", "+${transA.appliedDelta.favor}") else null,
                if (transA.appliedDelta.respect > 0) journalDetail("RESPECT", "+${transA.appliedDelta.respect}") else null,
                if (transA.appliedDelta.approval > 0) journalDetail("APPROVAL", "+${transA.appliedDelta.approval}") else null,
                if (transA.appliedDelta.gratitude > 0) journalDetail("GRATITUDE", "+${transA.appliedDelta.gratitude}") else null,
                if (transA.sincereBonusApplied || transB.sincereBonusApplied) journalDetail("SINCERE", "+20") else null,
                stageDetail?.let { journalDetail("STAGE", it.name) },
                cityId?.let { journalDetail("CITY", it.value) },
            ),
        )
    }

    private fun contextualHarmonyMessage(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        relationship: Relationship,
        favorDelta: Int,
    ): LocalizedText {
        val first = HeroParam(heroA.heroId, heroA.name)
        val second = HeroParam(heroB.heroId, heroB.name)
        val role = relationship.specialRole
        if (role == SpecialRelationType.BELOVED || role == SpecialRelationType.LOVER) {
            return JournalMessages.harmonyCourting(first, second, favorDelta)
        }
        if (role == SpecialRelationType.SPOUSE ||
            role == SpecialRelationType.SWORN_BOND ||
            role?.isBloodRelative == true
        ) {
            return JournalMessages.harmonyKinship(first, second, favorDelta)
        }
        val traitsA = NativeSocialRules.normalizedTraits(heroA)
        val traitsB = NativeSocialRules.normalizedTraits(heroB)
        if ("likewine" in traitsA && "likewine" in traitsB) {
            return JournalMessages.harmonyDrink(first, second, favorDelta)
        }
        val sharedMartial = ("likeforce" in traitsA && "likeforce" in traitsB) ||
            ("likeweapon" in traitsA && "likeweapon" in traitsB) ||
            (!heroA.isCivil && !heroB.isCivil && heroA.stats.valor >= 70 && heroB.stats.valor >= 70)
        if (sharedMartial) {
            return JournalMessages.harmonySpar(first, second, favorDelta)
        }
        val sameFaction = heroA.factionId != null && heroA.factionId == heroB.factionId
        val bothStrategists = (heroA.isCivil || heroA.stats.intelligence >= 70 || heroA.stats.politics >= 70) &&
            (heroB.isCivil || heroB.stats.intelligence >= 70 || heroB.stats.politics >= 70)
        if (sameFaction && bothStrategists) {
            return JournalMessages.harmonyCouncil(first, second, favorDelta)
        }
        val sharedHobby = traitsA.any { it in sharedHobbyJournalTraits && it in traitsB }
        if (sharedHobby) {
            return JournalMessages.harmonyHobby(first, second, favorDelta)
        }
        return JournalMessages.harmony(first, second, favorDelta)
    }

    private fun contextualConflictMessage(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        relationship: Relationship,
        totalCompat: Int,
        favorDelta: Int,
    ): LocalizedText {
        val first = HeroParam(heroA.heroId, heroA.name)
        val second = HeroParam(heroB.heroId, heroB.name)
        val aStance = relationship.stanceOf(heroA.heroId)
        val bStance = relationship.stanceOf(heroB.heroId)
        if (!aStance.isHostile && bStance.isHostile) {
            return JournalMessages.asymmetricSnub(first, second, favorDelta)
        }
        if (relationship.isHostile) {
            return JournalMessages.conflictFeud(first, second, favorDelta)
        }
        val traitsA = NativeSocialRules.normalizedTraits(heroA)
        val traitsB = NativeSocialRules.normalizedTraits(heroB)
        if (traitsA.any { it in hotTemperedTraits } && traitsB.any { it in hotTemperedTraits }) {
            return JournalMessages.conflictPride(first, second, favorDelta)
        }
        val crossFaction = heroA.factionId != null && heroB.factionId != null && heroA.factionId != heroB.factionId
        val wineClash = ("likewine" in traitsA && "hatewine" in traitsB) ||
            ("hatewine" in traitsA && "likewine" in traitsB)
        if (crossFaction || wineClash || totalCompat < 0) {
            return JournalMessages.conflictIdeology(first, second, favorDelta)
        }
        return JournalMessages.conflict(first, second, favorDelta)
    }

    private fun baseArgueChance(totalCompat: Int): Int = when {
        totalCompat >= 25 -> 5
        totalCompat >= 10 -> 8
        totalCompat >= -4 -> 12
        else -> 16 + (-totalCompat - 5) * 2
    }

    private fun maxArgueChancePercent(relationship: Relationship): Int {
        val minTier = minOf(relationship.aToB.level.tier, relationship.bToA.level.tier)
        return when {
            minTier <= RelationLevel.MORTAL_ENEMIES.tier -> MAX_BLOOD_FEUD_ARGUE_CHANCE_PERCENT
            minTier <= RelationLevel.ANTAGONISTIC.tier -> MAX_DEEP_HOSTILE_ARGUE_CHANCE_PERCENT
            minTier < 0 -> MAX_MILD_HOSTILE_ARGUE_CHANCE_PERCENT
            else -> MAX_ARGUE_CHANCE_PERCENT
        }
    }

    private fun relationArgueModifier(relationship: Relationship): Int {
        val minTier = minOf(relationship.aToB.level.tier, relationship.bToA.level.tier)
        if (minTier <= RelationLevel.MORTAL_ENEMIES.tier) return 35
        if (minTier <= RelationLevel.ANTAGONISTIC.tier) return 25
        if (minTier < 0) return 15
        val points = maxOf(relationship.mutualPoints, 0)
        return when (relationship.specialRole) {
            SpecialRelationType.SWORN_BOND,
            SpecialRelationType.SPOUSE,
            SpecialRelationType.FATHER,
            SpecialRelationType.MOTHER,
            SpecialRelationType.CHILD,
            SpecialRelationType.BROTHER,
            SpecialRelationType.SISTER,
            -> -3

            SpecialRelationType.BELOVED,
            SpecialRelationType.LOVER,
            -> -(points / 250)

            null -> if (relationship.aToB.stage.path == RelationPath.FRIENDSHIP ||
                relationship.bToA.stage.path == RelationPath.FRIENDSHIP
            ) {
                -(points / 250)
            } else {
                0
            }
        }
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
        const val MAX_MILD_HOSTILE_ARGUE_CHANCE_PERCENT = 55
        const val MAX_DEEP_HOSTILE_ARGUE_CHANCE_PERCENT = 65
        const val MAX_BLOOD_FEUD_ARGUE_CHANCE_PERCENT = 80
        const val HOT_TEMPERED_ARGUE_MODIFIER = 4
        const val CALM_ARGUE_MODIFIER = -2
        const val ARGUE_FAVOR_DELTA = -15
        const val MIN_NEGATIVE_FAVOR = NativeSocialRules.MIN_NEGATIVE_FAVOR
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

        private val sharedHobbyJournalTraits: Set<String> = setOf(
            "likebook",
            "likehorse",
            "liketreasure",
            "likewise",
            "likerule",
        )
    }
}
