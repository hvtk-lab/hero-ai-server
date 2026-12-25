package io.github.hvtklab.heroai.server.domain.social.feature.interaction

import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.common.random.RandomSampling
import io.github.hvtklab.heroai.server.domain.common.random.WeightedChoice
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityCalculator
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.compatibility.PairCompatibility
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.scheduling.SocialSchedule
import io.github.hvtklab.heroai.server.domain.social.settings.ConflictLevel
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import kotlin.random.Random
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
class DailySocialProcessor(
    private val random: Random = Random.Default,
    private val intervalDays: Int = SocialSchedule.DEFAULT_INTERVAL_DAYS,
    private val interactionsPerHeroPerYear: Int = SocialSchedule.DEFAULT_INTERACTIONS_PER_HERO_PER_YEAR,
    private val nextCommandId: () -> CommandId = { CommandId("cmd-${Uuid.generateV7()}") },
    settings: SocialSettings? = null,
) {
    internal fun withSettings(snapshot: SocialSettings) =
        DailySocialProcessor(random, intervalDays, interactionsPerHeroPerYear, nextCommandId, snapshot)

    private val schedule = SocialSchedule(
        settings?.socialIntervalDays ?: intervalDays,
        settings?.interactionsPerHeroPerYear ?: interactionsPerHeroPerYear,
    )
    private val interactions = SocialInteractionResolver(random, nextCommandId, settings?.conflictLevel ?: ConflictLevel.NORMAL)

    fun scheduledGameDays(
        currentGameDay: Int,
        lastSocialGameDay: Int,
        maxSteps: Int = SocialSchedule.MAX_CATCHUP_STEPS_PER_TICK,
    ) = schedule.scheduledGameDays(currentGameDay, lastSocialGameDay, maxSteps)

    fun computePairQuota(eligibleHeroCount: Int) = schedule.computePairQuota(eligibleHeroCount)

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

    fun computeArgueChance(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        relationship: Relationship,
        totalCompat: Int,
    ): Int = interactions.computeArgueChance(heroA, heroB, relationship, totalCompat)

    /**
     * Runs one province-scoped social round via partial Fisher-Yates initiator selection and weighted roulette peer choice.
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

            // Resolve before drawing the next pair so both steps consume the same random stream in order.
            outcomes += interactions.resolve(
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
            val specialRole = relationship?.specialRole
            val compatibility = PairCompatibility(
                base = CompatibilityCalculator.evaluate(heroA, heroB),
                dynamic = relationship?.compatibility ?: DynamicCompatibility(),
            )
            val points = maxOf(relationship?.stanceOf(heroA.heroId)?.total ?: 0, 0)
            val baseWeight = computeCandidateWeight(
                points = points,
                totalCompat = compatibility.total,
                isCourting = specialRole == SpecialRelationType.BELOVED || specialRole == SpecialRelationType.LOVER,
                sameCity = heroA.cityId != null && heroA.cityId == heroB.cityId,
                sameFaction = heroA.factionId != null && heroA.factionId == heroB.factionId,
            )
            val weight = if (relationship?.isHostile == true) baseWeight * HOSTILE_WEIGHT_MULTIPLIER else baseWeight

            choices += WeightedChoice(value = heroB, weight = weight)
        }
        return choices
    }

    companion object {
        const val SAME_CITY_WEIGHT_MULTIPLIER = 1.5
        const val SAME_FACTION_WEIGHT_MULTIPLIER = 1.35
        const val HOSTILE_WEIGHT_MULTIPLIER = 0.35
    }
}
