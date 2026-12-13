package io.github.hvtklab.heroai.server.domain.social

import io.github.hvtklab.heroai.contract.bridge.command.AdjustRelationMetricsCommand
import io.github.hvtklab.heroai.contract.bridge.command.NotificationImportance
import io.github.hvtklab.heroai.contract.bridge.command.ServerCommand
import io.github.hvtklab.heroai.contract.bridge.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.bridge.event.DayTickEvent
import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.RelationMetrics
import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.i18n.TextParam
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.common.random.RandomSampling
import io.github.hvtklab.heroai.server.domain.common.random.WeightedChoice
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
class DailySocialProcessor(
    private val random: Random = Random.Default,
    private val intervalDays: Int = DEFAULT_INTERVAL_DAYS,
    private val interactionsPerHeroPerYear: Int = DEFAULT_INTERACTIONS_PER_HERO_PER_YEAR,
    private val nextCommandId: () -> CommandId = { CommandId("cmd-${Uuid.generateV7()}") },
    private val settings: SocialSettings? = null,
) {
    internal fun withSettings(snapshot: SocialSettings) =
        DailySocialProcessor(random, intervalDays, interactionsPerHeroPerYear, nextCommandId, snapshot)

    private fun effectiveIntervalDays(): Int =
        (settings?.socialIntervalDays ?: intervalDays).coerceAtLeast(1)

    private fun effectiveInteractionsPerYear(): Int =
        (settings?.interactionsPerHeroPerYear ?: interactionsPerHeroPerYear).coerceAtLeast(1)

    fun scheduledGameDays(
        currentGameDay: Int,
        lastSocialGameDay: Int,
        maxSteps: Int = MAX_CATCHUP_STEPS_PER_TICK,
    ): List<Int> {
        val step = effectiveIntervalDays()
        if (currentGameDay <= lastSocialGameDay) return emptyList()
        val totalSteps = (currentGameDay - lastSocialGameDay) / step
        if (totalSteps <= 0) return emptyList()
        val boundedSteps = minOf(totalSteps, maxSteps.coerceAtLeast(1))
        val firstIndex = totalSteps - boundedSteps + 1
        return (firstIndex..totalSteps).map { idx -> lastSocialGameDay + idx * step }
    }

    fun computePairQuota(eligibleHeroCount: Int): Int {
        if (eligibleHeroCount < 2) return 0
        val stepsPerYear = DAYS_PER_YEAR / effectiveIntervalDays()
        val raw = ((eligibleHeroCount * effectiveInteractionsPerYear()) / (2.0 * stepsPerYear)).roundToInt()
        return raw.coerceIn(1, eligibleHeroCount / 2)
    }

    fun computeCandidateWeight(
        points: Int,
        totalCompat: Int,
        isCourting: Boolean,
        sameCity: Boolean,
        sameFaction: Boolean,
    ): Double {
        val effectiveCompat = when {
            points == 0 && !isCourting -> 0.0
            points < 300 && !isCourting -> totalCompat * (0.15 + random.nextDouble() * 0.30)
            points < 600 && !isCourting -> totalCompat * (0.50 + random.nextDouble() * 0.30)
            else -> totalCompat.toDouble()
        }
        val baseWeight = maxOf(0.1, 1.0 + (points / 200.0) + (effectiveCompat / 20.0))
        val cityFactor = if (sameCity) SAME_CITY_WEIGHT_MULTIPLIER else 1.0
        val factionFactor = if (sameFaction) SAME_FACTION_WEIGHT_MULTIPLIER else 1.0
        return baseWeight * cityFactor * factionFactor
    }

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
        val multiplier = (settings?.conflictLevel ?: ConflictLevel.NORMAL).multiplier
        val scaled = ((base + relationMod + traitMod) * multiplier).roundToInt()
        return scaled.coerceIn(MIN_ARGUE_CHANCE_PERCENT, MAX_ARGUE_CHANCE_PERCENT)
    }

    /**
     * Runs one province-scoped weekly social tick via partial Fisher-Yates initiator selection and weighted roulette peer choice.
     *
     * Complexity:
     * - Time: Typical `O(N + Q * M * (T + 1))`, Worst-case `O(N * M * (T + 1))` when initiators repeatedly fail to find idle peers;
     *   where `N = event.heroes.size`, `Q <= N / 2` is [computePairQuota], `M <= N` is province peer count, and `T` is avg traits per hero.
     * - Space: `O(N + Q)` for province grouping, `busyThisTick` hash set, and generated outcomes.
     */
    fun process(
        event: DayTickEvent,
        existingRelationships: Map<HeroPair, Relationship>,
        playerHeroId: HeroId? = null,
        overrideGameDay: Int = event.date.gameDay,
    ): List<SocialInteractionOutcome> {
        val byProvince = event.heroes
            .filter { it.provinceId != null }
            .groupBy { it.provinceId!! }
            .filterValues { it.size >= 2 }

        if (byProvince.isEmpty()) return emptyList()

        val eligibleHeroes = byProvince.values.flatten()
        val pairQuota = computePairQuota(eligibleHeroes.size)
        if (pairQuota <= 0) return emptyList()

        val busyThisTick = hashSetOf<HeroId>()
        val outcomes = mutableListOf<SocialInteractionOutcome>()
        val gameDay = overrideGameDay

        RandomSampling.forEachPartialShuffled(eligibleHeroes, random) { heroA ->
            if (heroA.heroId in busyThisTick) return@forEachPartialShuffled true

            val provincePeers = byProvince[heroA.provinceId] ?: return@forEachPartialShuffled true
            val choices = buildPeerChoices(heroA, provincePeers, busyThisTick, existingRelationships)
            if (choices.isEmpty()) return@forEachPartialShuffled true

            val heroB = RandomSampling.pickWeighted(choices, random)
            busyThisTick += heroA.heroId
            busyThisTick += heroB.heroId

            val pair = HeroPair.of(heroA.heroId, heroB.heroId)
            val relationship = existingRelationships[pair] ?: Relationship(pair = pair)
            val compatibility = PairCompatibility(
                base = CompatibilityCalculator.evaluate(heroA, heroB),
                dynamic = relationship.compatibility,
            )

            outcomes += resolveInteraction(
                heroA = heroA,
                heroB = heroB,
                relationship = relationship,
                compatibility = compatibility,
                gameDay = gameDay,
                playerHeroId = playerHeroId,
            )

            outcomes.size < pairQuota
        }

        return outcomes
    }

    /**
     * Builds weighted roulette candidates from idle peers in the same province.
     *
     * Complexity: Time `O(M * (T + 1))`, Space `O(M)` where `M = provincePeers.size` and `T` is avg traits per hero.
     */
    private fun buildPeerChoices(
        heroA: HeroSnapshot,
        provincePeers: List<HeroSnapshot>,
        busyThisTick: Set<HeroId>,
        existingRelationships: Map<HeroPair, Relationship>,
    ): List<WeightedChoice<HeroSnapshot>> {
        val choices = mutableListOf<WeightedChoice<HeroSnapshot>>()
        for (heroB in provincePeers) {
            if (heroB.heroId == heroA.heroId || heroB.heroId in busyThisTick) continue

            val pair = HeroPair.of(heroA.heroId, heroB.heroId)
            val relationship = existingRelationships[pair]
            val relationType = relationship?.type ?: HeroRelationType.STRANGER
            val compatibility = PairCompatibility(
                base = CompatibilityCalculator.evaluate(heroA, heroB),
                dynamic = relationship?.compatibility ?: DynamicCompatibility(),
            )
            val points = maxOf(relationship?.metrics?.total ?: 0, 0)
            val weight = computeCandidateWeight(
                points = points,
                totalCompat = compatibility.total,
                isCourting = relationType == HeroRelationType.LOVER,
                sameCity = heroA.cityId != null && heroA.cityId == heroB.cityId,
                sameFaction = heroA.factionId != null && heroA.factionId == heroB.factionId,
            )

            choices += WeightedChoice(value = heroB, weight = weight)
        }
        return choices
    }

    private fun resolveInteraction(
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
            buildConflictOutcome(heroA, heroB, relationship, gameDay, involvesPlayer, partner)
        } else {
            buildHarmonyOutcome(heroA, heroB, relationship, compatibility.total, gameDay, involvesPlayer, partner)
        }
    }

    private fun buildConflictOutcome(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        relationship: Relationship,
        gameDay: Int,
        involvesPlayer: Boolean,
        partner: HeroSnapshot,
    ): SocialInteractionOutcome {
        val updatedFavor = (relationship.metrics.favor + ARGUE_FAVOR_DELTA).coerceAtLeast(0)
        val appliedFavorDelta = updatedFavor - relationship.metrics.favor
        val delta = RelationMetrics(favor = appliedFavorDelta)
        val updatedMetrics = relationship.metrics.copy(
            favor = updatedFavor,
        )
        val updatedCompat = relationship.compatibility.addSocial(ARGUE_SOCIAL_COMPAT_DELTA)
        val updated = FriendshipStageUpdater.updateStage(
            relationship.copy(
                metrics = updatedMetrics,
                compatibility = updatedCompat,
                lastInteractionDay = gameDay,
            ),
        )

        val commands = mutableListOf<ServerCommand>()
        FriendshipStageUpdater.transitionCommand(relationship, updated, nextCommandId)?.let { commands += it }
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
            cityId = heroA.cityId ?: heroB.cityId,
            commands = commands,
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
        if (relationship.type == HeroRelationType.LOVER) {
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
        val updated = FriendshipStageUpdater.updateStage(
            relationship.copy(
                metrics = updatedMetrics,
                compatibility = updatedCompat,
                lastInteractionDay = gameDay,
            ),
        )

        val commands = mutableListOf<ServerCommand>()
        FriendshipStageUpdater.transitionCommand(relationship, updated, nextCommandId)?.let { commands += it }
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
            cityId = heroA.cityId ?: heroB.cityId,
            commands = commands,
        )
    }

    private fun baseArgueChance(totalCompat: Int): Int = when {
        totalCompat >= 25 -> 5
        totalCompat >= 10 -> 8
        totalCompat >= -4 -> 12
        else -> 16 + (-totalCompat - 5) * 2
    }

    private fun relationArgueModifier(relationType: HeroRelationType, points: Int): Int = when (relationType) {
        HeroRelationType.SWORN_SIBLING,
        HeroRelationType.SPOUSE,
        HeroRelationType.PARENT,
        HeroRelationType.CHILD,
        HeroRelationType.SIBLING,
        -> -3

        HeroRelationType.LOVER,
        HeroRelationType.CLOSE_FRIEND,
        HeroRelationType.FRIEND,
        -> -(points / 250)

        HeroRelationType.RIVAL -> 15
        HeroRelationType.ACQUAINTANCE,
        HeroRelationType.STRANGER,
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
        const val DEFAULT_INTERVAL_DAYS = 7
        const val MAX_CATCHUP_STEPS_PER_TICK = 8
        const val DEFAULT_INTERACTIONS_PER_HERO_PER_YEAR = 15
        const val DAYS_PER_YEAR = 360.0
        const val SAME_CITY_WEIGHT_MULTIPLIER = 1.5
        const val SAME_FACTION_WEIGHT_MULTIPLIER = 1.35

        const val MIN_ARGUE_CHANCE_PERCENT = 5
        const val MAX_ARGUE_CHANCE_PERCENT = 50
        const val HOT_TEMPERED_ARGUE_MODIFIER = 4
        const val CALM_ARGUE_MODIFIER = -2
        const val ARGUE_FAVOR_DELTA = -15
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
