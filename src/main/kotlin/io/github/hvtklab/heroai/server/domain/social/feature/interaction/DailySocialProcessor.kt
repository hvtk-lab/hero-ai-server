package io.github.hvtklab.heroai.server.domain.social.feature.interaction

import io.github.hvtklab.heroai.contract.event.DayTickEvent
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.common.random.RandomSampling
import io.github.hvtklab.heroai.server.domain.common.random.WeightedChoice
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityCalculator
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.compatibility.PairCompatibility
import io.github.hvtklab.heroai.server.domain.social.model.NativeSocialRules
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
            val choices = buildPeerChoices(heroA, provincePeers, busyThisTick, existingRelationships, gameDay)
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
        gameDay: Int,
    ): List<WeightedChoice<HeroSnapshot>> {
        val choices = mutableListOf<WeightedChoice<HeroSnapshot>>()
        val actorTraits = NativeSocialRules.normalizedTraits(heroA)
        val likesFriends = "likefriends" in actorTraits
        val cautiousFriends = "cautiousfriends" in actorTraits

        for (heroB in provincePeers) {
            if (heroB.heroId == heroA.heroId || heroB.heroId in busyThisTick) continue

            val pair = HeroPair.of(heroA.heroId, heroB.heroId)
            val relationship = existingRelationships[pair]
            val specialRole = relationship?.specialRole
            val aStance = relationship?.stanceOf(heroA.heroId)
            val bStance = relationship?.stanceOf(heroB.heroId)
            val compatibility = PairCompatibility(
                base = CompatibilityCalculator.evaluate(heroA, heroB),
                dynamic = relationship?.compatibility ?: DynamicCompatibility(),
            )
            val rawPoints = maxOf(aStance?.total ?: 0, 0)
            val effectivePoints = if (
                (specialRole == SpecialRelationType.SPOUSE || specialRole == SpecialRelationType.SWORN_BOND) &&
                rawPoints > BOND_SATURATION_POINTS
            ) {
                BOND_SATURATION_POINTS
            } else {
                rawPoints
            }
            val sameCity = heroA.cityId != null && heroA.cityId == heroB.cityId
            val sameFaction = heroA.factionId != null && heroA.factionId == heroB.factionId
            val crossFaction = heroA.factionId != null && heroB.factionId != null && !sameFaction

            var weight = computeCandidateWeight(
                points = effectivePoints,
                totalCompat = compatibility.total,
                isCourting = specialRole == SpecialRelationType.BELOVED || specialRole == SpecialRelationType.LOVER,
                sameCity = sameCity,
                sameFaction = sameFaction,
            )

            // Tiered directional hostility weight: blood feuds rarely meet; one-way hostility still allows visits.
            val aTier = aStance?.level?.tier ?: 0
            val bTier = bStance?.level?.tier ?: 0
            weight *= when {
                aTier <= RelationLevel.MORTAL_ENEMIES.tier -> BLOOD_FEUD_WEIGHT_MULTIPLIER
                aTier <= RelationLevel.ANTAGONISTIC.tier -> DEEP_HOSTILE_WEIGHT_MULTIPLIER
                aTier < 0 -> MILD_HOSTILE_WEIGHT_MULTIPLIER
                bTier < 0 -> ONE_WAY_HOSTILE_WEIGHT_MULTIPLIER
                else -> 1.0
            }

            // Recency damping prevents the same high-point pair from monopolizing province slots every week.
            if (relationship != null &&
                relationship.lastInteractionDay > 0 &&
                gameDay > relationship.lastInteractionDay &&
                gameDay - relationship.lastInteractionDay < RECENCY_DAMPING_DAYS
            ) {
                weight *= RECENCY_DAMPING_MULTIPLIER
            }

            // Same-city family / sworn / spouse gathering boost.
            if (sameCity && specialRole != null) {
                weight *= SAME_CITY_BOND_MULTIPLIER
            }

            // Cross-faction penalty unless already close friends or sharing a special bond.
            if (crossFaction && specialRole == null && aTier < RelationLevel.GOOD_FRIEND.tier) {
                weight *= CROSS_FACTION_WEIGHT_MULTIPLIER
            }

            // Initiator temperament preference.
            if (likesFriends && rawPoints < 300) {
                weight *= LIKE_FRIENDS_NEWCOMER_MULTIPLIER
            } else if (cautiousFriends) {
                weight *= if (sameFaction || rawPoints >= 300) {
                    CAUTIOUS_FAMILIAR_MULTIPLIER
                } else {
                    CAUTIOUS_STRANGER_MULTIPLIER
                }
            }

            choices += WeightedChoice(value = heroB, weight = maxOf(0.01, weight))
        }
        return choices
    }

    companion object {
        const val SAME_CITY_WEIGHT_MULTIPLIER = 1.5
        const val SAME_FACTION_WEIGHT_MULTIPLIER = 1.35
        const val HOSTILE_WEIGHT_MULTIPLIER = 0.35
        const val MILD_HOSTILE_WEIGHT_MULTIPLIER = 0.55
        const val DEEP_HOSTILE_WEIGHT_MULTIPLIER = 0.25
        const val BLOOD_FEUD_WEIGHT_MULTIPLIER = 0.08
        const val ONE_WAY_HOSTILE_WEIGHT_MULTIPLIER = 0.75
        const val RECENCY_DAMPING_DAYS = 21
        const val RECENCY_DAMPING_MULTIPLIER = 0.5
        const val BOND_SATURATION_POINTS = 1500
        const val SAME_CITY_BOND_MULTIPLIER = 1.3
        const val CROSS_FACTION_WEIGHT_MULTIPLIER = 0.65
        const val LIKE_FRIENDS_NEWCOMER_MULTIPLIER = 1.25
        const val CAUTIOUS_FAMILIAR_MULTIPLIER = 1.2
        const val CAUTIOUS_STRANGER_MULTIPLIER = 0.8
    }
}
