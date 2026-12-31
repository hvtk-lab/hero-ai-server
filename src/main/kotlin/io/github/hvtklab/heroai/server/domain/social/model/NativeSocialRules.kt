package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.contract.social.model.RelationPath
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import kotlin.math.roundToInt

/**
 * Per-hero positive ceilings for secondary metrics derived from native traits (`CMPHILOMNMC` / profile getters):
 * - Respect: `Appreciate` -> 300, `Proud` -> 100, default -> 200 (300 takes precedence).
 * - Gratitude: `Grate` -> 300, `Indifferent` -> 100, default -> 200.
 * - Approval: `Persistent` -> 300, `Free` -> 100, default -> 200.
 */
data class TraitCaps(
    val respectCap: Int = DEFAULT_SECONDARY_CAP,
    val gratitudeCap: Int = DEFAULT_SECONDARY_CAP,
    val approvalCap: Int = DEFAULT_SECONDARY_CAP,
) {
    companion object {
        const val HIGH_SECONDARY_CAP = 300
        const val DEFAULT_SECONDARY_CAP = 200
        const val LOW_SECONDARY_CAP = 100
    }
}

/**
 * Result of applying a metric delta to one directed stance (`owner -> target`), including
 * native trait caps, hysteresis stage transitions, and any `Sincere` promotion bonus.
 */
data class StanceTransition(
    val previous: DirectionalStance,
    val updated: DirectionalStance,
    val appliedDelta: RelationMetrics,
    val promotedStage: RelationStage? = null,
    val demotedStage: RelationStage? = null,
    val sincereBonusApplied: Boolean = false,
) {
    val previousLevel: RelationLevel get() = previous.level
    val updatedLevel: RelationLevel get() = updated.level
    val hostilityEscalated: Boolean
        get() = updatedLevel.tier < 0 && updatedLevel.tier < previousLevel.tier
    val hostilityEased: Boolean
        get() = previousLevel.tier < 0 && updatedLevel.tier > previousLevel.tier
}

/**
 * Native-derived progression, cap, hysteresis, and contextual delta rules for `NPC <-> NPC`
 * directed relationships (mirroring traced Steam build 27142855 `CMPHILOMNMC` & profile rules).
 */
object NativeSocialRules {
    const val MIN_NEGATIVE_FAVOR = -1200
    const val DEFAULT_FAVOR_CAP = 600
    const val GOOD_FRIEND_FAVOR_CAP = 700
    const val BEST_FRIEND_FAVOR_CAP = 800
    const val ROMANCE_FAVOR_CAP = 1200

    const val ENTRY_SAME_SEX_THRESHOLD = 300
    const val ENTRY_OPPOSITE_SEX_THRESHOLD = 400
    const val GOOD_FRIEND_TOTAL_THRESHOLD = 700
    const val GOOD_FRIEND_FAVOR_MIN = 200
    const val BEST_FRIEND_TOTAL_THRESHOLD = 1000
    const val BEST_FRIEND_FAVOR_MIN = 400

    const val DEMOTE_FRIEND_THRESHOLD = 150
    const val DEMOTE_GOOD_FRIEND_SAME_SEX_THRESHOLD = 400
    const val DEMOTE_GOOD_FRIEND_OPPOSITE_SEX_THRESHOLD = 500
    const val DEMOTE_BEST_FRIEND_THRESHOLD = 700

    const val LIKE_FRIENDS_OFFSET = -50
    const val CAUTIOUS_FRIENDS_OFFSET = 100
    const val SINCERE_THRESHOLD_OFFSET = 50
    const val SINCERE_PROMOTION_FAVOR_BONUS = 20

    private val hotTemperedTraits = setOf("proud", "hottempered", "arrogant", "reckless")
    private val calmTraits = setOf("calm", "humble", "gentle", "wise")
    internal val hobbyTraits = setOf(
        "likewine", "likeforce", "likewise", "likerule", "likebook",
        "likehorse", "likeweapon", "liketreasure", "curious", "appreciate",
    )

    fun normalizedTraits(hero: HeroSnapshot?): Set<String> =
        hero?.traits
            ?.asSequence()
            ?.map { it.trim().lowercase() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()

    fun traitCaps(hero: HeroSnapshot?): TraitCaps {
        val traits = normalizedTraits(hero)
        val respect = when {
            "appreciate" in traits -> TraitCaps.HIGH_SECONDARY_CAP
            "proud" in traits -> TraitCaps.LOW_SECONDARY_CAP
            else -> TraitCaps.DEFAULT_SECONDARY_CAP
        }
        val gratitude = when {
            "grate" in traits -> TraitCaps.HIGH_SECONDARY_CAP
            "indifferent" in traits -> TraitCaps.LOW_SECONDARY_CAP
            else -> TraitCaps.DEFAULT_SECONDARY_CAP
        }
        val approval = when {
            "persistent" in traits -> TraitCaps.HIGH_SECONDARY_CAP
            "free" in traits -> TraitCaps.LOW_SECONDARY_CAP
            else -> TraitCaps.DEFAULT_SECONDARY_CAP
        }
        return TraitCaps(respectCap = respect, gratitudeCap = gratitude, approvalCap = approval)
    }

    fun favorCap(
        currentLevel: RelationLevel,
        specialRole: SpecialRelationType?,
    ): Int = when (specialRole) {
        SpecialRelationType.SWORN_BOND,
        SpecialRelationType.SPOUSE,
        -> Int.MAX_VALUE

        SpecialRelationType.BELOVED,
        SpecialRelationType.LOVER,
        -> ROMANCE_FAVOR_CAP

        else -> when {
            currentLevel.tier >= RelationLevel.BEST_FRIEND.tier -> BEST_FRIEND_FAVOR_CAP
            currentLevel.tier == RelationLevel.GOOD_FRIEND.tier -> GOOD_FRIEND_FAVOR_CAP
            else -> DEFAULT_FAVOR_CAP
        }
    }

    fun isOppositeSex(owner: HeroSnapshot?, target: HeroSnapshot?): Boolean =
        owner != null &&
            target != null &&
            owner.gender != HeroGender.UNKNOWN &&
            target.gender != HeroGender.UNKNOWN &&
            owner.gender != target.gender

    /**
     * Soft diminishing-return multiplier on positive Favor gains for ordinary friendships,
     * paired with the native `+50%` social bonus while `BELOVED` or `LOVER`.
     */
    fun diminishingFavorMultiplier(
        currentTotal: Int,
        specialRole: SpecialRelationType?,
    ): Double = when {
        specialRole == SpecialRelationType.BELOVED || specialRole == SpecialRelationType.LOVER -> 1.50
        currentTotal >= 700 -> 0.70
        currentTotal >= 300 -> 0.85
        else -> 1.00
    }

    /**
     * Computes a directional 4-metric harmony delta for `actor -> target` using context
     * (capability gap -> Respect, shared hobbies/faction/compat -> Approval, co-location/faction -> Gratitude).
     * While [currentStance] is hostile (`tier < 0`), secondary gains are suppressed and reconciliation
     * favor gains are dampened (`0.35x` for Bitter Enemies..Blood Feud, `0.60x` for At Odds..Antagonistic)
     * so deep feuds cannot be washed away overnight.
     */
    fun computeContextualHarmonyDelta(
        actor: HeroSnapshot,
        target: HeroSnapshot,
        currentStance: DirectionalStance,
        specialRole: SpecialRelationType?,
        baseFavorGain: Int,
        baseCompat: Int,
    ): RelationMetrics {
        if (currentStance.isHostile) {
            val hostilityScale = if (currentStance.level.tier <= RelationLevel.BITTER_ENEMIES.tier) 0.35 else 0.60
            val reconciliationFavor = maxOf(2, (baseFavorGain * hostilityScale).roundToInt())
            return RelationMetrics(favor = reconciliationFavor)
        }

        val actorTraits = normalizedTraits(actor)
        val targetTraits = normalizedTraits(target)

        val scaledFavor = maxOf(
            4,
            (baseFavorGain * diminishingFavorMultiplier(currentStance.total, specialRole)).roundToInt(),
        )

        val respectBonus = computeRespectGain(actor, target, actorTraits)
        val approvalBonus = computeApprovalGain(actor, target, actorTraits, targetTraits, baseCompat)
        val gratitudeBonus = computeGratitudeGain(actor, target, actorTraits)

        return RelationMetrics(
            favor = scaledFavor,
            respect = respectBonus,
            gratitude = gratitudeBonus,
            approval = approvalBonus,
        )
    }

    /**
     * Scales conflict favor loss per hero personality so arguments naturally create
     * asymmetric resentment (`Proud`/`HotTempered` lose more than `Calm`/`Gentle`).
     */
    fun computeConflictFavorDelta(actor: HeroSnapshot?, baseNegativeDelta: Int): Int {
        val traits = normalizedTraits(actor)
        val factor = when {
            traits.any { it in hotTemperedTraits } -> 1.35
            traits.any { it in calmTraits } -> 0.65
            else -> 1.0
        }
        return (baseNegativeDelta * factor).roundToInt().coerceAtMost(-1)
    }

    /**
     * Applies [delta] to [stance] for `owner -> target`, clamping positive metrics by trait & stage caps
     * (never forcibly truncating already-higher values from native sync), then evaluating native
     * hysteresis stage transitions and `Sincere` promotion bonus.
     */
    fun applyMetricDelta(
        stance: DirectionalStance,
        delta: RelationMetrics,
        owner: HeroSnapshot?,
        target: HeroSnapshot?,
        specialRole: SpecialRelationType?,
    ): StanceTransition {
        val caps = traitCaps(owner)
        val currentLevel = stance.level
        val maxFavor = favorCap(currentLevel, specialRole)

        val nextFavor = clampPositiveMetric(
            current = stance.metrics.favor,
            delta = delta.favor,
            cap = maxFavor,
            floor = minOf(MIN_NEGATIVE_FAVOR, stance.metrics.favor),
        )
        val nextRespect = clampPositiveMetric(stance.metrics.respect, delta.respect, caps.respectCap, floor = 0)
        val nextGratitude = clampPositiveMetric(stance.metrics.gratitude, delta.gratitude, caps.gratitudeCap, floor = 0)
        val nextApproval = clampPositiveMetric(stance.metrics.approval, delta.approval, caps.approvalCap, floor = 0)

        var workingMetrics = RelationMetrics(
            favor = nextFavor,
            respect = nextRespect,
            gratitude = nextGratitude,
            approval = nextApproval,
        )

        val ownerTraits = normalizedTraits(owner)
        val oppositeSex = isOppositeSex(owner, target)
        val stageResult = evaluateStageTransition(
            currentStage = stance.stage,
            metrics = workingMetrics,
            specialRole = specialRole,
            ownerTraits = ownerTraits,
            oppositeSex = oppositeSex,
        )

        var sincereApplied = false
        if (stageResult.promoted && "sincere" in ownerTraits) {
            val postPromoLevel = FriendshipStages.levelForPoints(workingMetrics.total, stageResult.stage, specialRole, stance.capAtBestFriend)
            val postPromoCap = favorCap(postPromoLevel, specialRole)
            val boostedFavor = clampPositiveMetric(
                current = workingMetrics.favor,
                delta = SINCERE_PROMOTION_FAVOR_BONUS,
                cap = postPromoCap,
                floor = minOf(MIN_NEGATIVE_FAVOR, workingMetrics.favor),
            )
            if (boostedFavor != workingMetrics.favor) {
                workingMetrics = workingMetrics.copy(favor = boostedFavor)
                sincereApplied = true
            }
        }

        val updated = stance.copy(
            metrics = workingMetrics,
            stage = stageResult.stage,
        )
        val applied = RelationMetrics(
            favor = updated.metrics.favor - stance.metrics.favor,
            respect = updated.metrics.respect - stance.metrics.respect,
            gratitude = updated.metrics.gratitude - stance.metrics.gratitude,
            approval = updated.metrics.approval - stance.metrics.approval,
        )
        return StanceTransition(
            previous = stance,
            updated = updated,
            appliedDelta = applied,
            promotedStage = stageResult.stage.takeIf { stageResult.promoted },
            demotedStage = stageResult.stage.takeIf { stageResult.demoted },
            sincereBonusApplied = sincereApplied,
        )
    }

    /**
     * Evaluates hysteresis stage transitions for ordinary friendship (or upgrades sworn stage on score)
     * without changing metrics.
     */
    fun evaluateStageOnly(
        stance: DirectionalStance,
        owner: HeroSnapshot?,
        target: HeroSnapshot?,
        specialRole: SpecialRelationType?,
    ): DirectionalStance {
        val result = evaluateStageTransition(
            currentStage = stance.stage,
            metrics = stance.metrics,
            specialRole = specialRole,
            ownerTraits = normalizedTraits(owner),
            oppositeSex = isOppositeSex(owner, target),
        )
        return if (result.stage == stance.stage) stance else stance.copy(stage = result.stage)
    }

    /**
     * Constructs a cap-consistent directional stance from a native `outgoingLevels` observation
     * (`owner -> target`), preserving exact negative tiers (`-6..-1`) and positive tiers (`+1..+7`).
     */
    fun seedStanceFromLevel(
        level: RelationLevel,
        owner: HeroSnapshot?,
        target: HeroSnapshot?,
        specialRole: SpecialRelationType? = null,
    ): DirectionalStance {
        val oppositeSex = isOppositeSex(owner, target)
        val caps = traitCaps(owner)

        val negativeStage = if (specialRole?.isBloodRelative == true) specialRole.defaultStage() else RelationStage.NONE

        return when (level) {
            RelationLevel.BLOOD_FEUD -> DirectionalStance(RelationMetrics(favor = -950), negativeStage)
            RelationLevel.MORTAL_ENEMIES -> DirectionalStance(RelationMetrics(favor = -750), negativeStage)
            RelationLevel.BITTER_ENEMIES -> DirectionalStance(RelationMetrics(favor = -550), negativeStage)
            RelationLevel.ANTAGONISTIC -> DirectionalStance(RelationMetrics(favor = -350), negativeStage)
            RelationLevel.GRUDGE -> DirectionalStance(RelationMetrics(favor = -200), negativeStage)
            RelationLevel.AT_ODDS -> DirectionalStance(RelationMetrics(favor = -80), negativeStage)
            RelationLevel.UNACQUAINTED -> DirectionalStance(RelationMetrics(), RelationStage.NONE)
            RelationLevel.ACQUAINTED -> DirectionalStance(RelationMetrics(favor = 150), RelationStage.NONE)
            RelationLevel.FRIEND -> DirectionalStance(
                metrics = RelationMetrics(favor = 350),
                stage = specialRole?.defaultStage() ?: if (oppositeSex) RelationStage.OPPOSITE_SEX_FRIEND else RelationStage.FRIEND,
            )
            RelationLevel.GOOD_FRIEND -> DirectionalStance(
                metrics = distributePositivePoints(targetTotal = 650, favorCap = GOOD_FRIEND_FAVOR_CAP, caps = caps, minFavor = 350),
                stage = specialRole?.defaultStage() ?: if (oppositeSex) RelationStage.OPPOSITE_SEX_GOOD_FRIEND else RelationStage.GOOD_FRIEND,
            )
            RelationLevel.BEST_FRIEND -> DirectionalStance(
                metrics = distributePositivePoints(targetTotal = 1050, favorCap = BEST_FRIEND_FAVOR_CAP, caps = caps, minFavor = 550),
                stage = specialRole?.defaultStage() ?: if (oppositeSex) RelationStage.OPPOSITE_SEX_BEST_FRIEND else RelationStage.BEST_FRIEND,
            )
            RelationLevel.BONDED -> DirectionalStance(
                metrics = distributePositivePoints(
                    targetTotal = 1350,
                    favorCap = favorCap(RelationLevel.BONDED, specialRole),
                    caps = caps,
                    minFavor = 750,
                ),
                stage = specialRole?.defaultStage() ?: if (oppositeSex) RelationStage.OPPOSITE_SEX_BEST_FRIEND else RelationStage.BEST_FRIEND,
            )
            RelationLevel.KINDRED -> DirectionalStance(
                metrics = RelationMetrics(favor = 1650),
                stage = if (specialRole == SpecialRelationType.SWORN_BOND) RelationStage.GOOD_BROTHER else specialRole?.defaultStage() ?: RelationStage.GOOD_BROTHER,
            )
            RelationLevel.LIFEBOUND -> DirectionalStance(
                metrics = RelationMetrics(favor = 2550),
                stage = if (specialRole == SpecialRelationType.SWORN_BOND) RelationStage.BEST_BROTHER else specialRole?.defaultStage() ?: RelationStage.BEST_BROTHER,
            )
        }
    }

    /** Recommended social compatibility floor for a native negative outgoing level. */
    fun negativeSocialCompatFloor(level: RelationLevel): Int? = when (level) {
        RelationLevel.BLOOD_FEUD -> -6
        RelationLevel.MORTAL_ENEMIES -> -5
        RelationLevel.BITTER_ENEMIES -> -4
        RelationLevel.ANTAGONISTIC -> -4
        RelationLevel.GRUDGE -> -3
        RelationLevel.AT_ODDS -> -2
        else -> null
    }

    private data class StageEval(
        val stage: RelationStage,
        val promoted: Boolean = false,
        val demoted: Boolean = false,
    )

    private fun evaluateStageTransition(
        currentStage: RelationStage,
        metrics: RelationMetrics,
        specialRole: SpecialRelationType?,
        ownerTraits: Set<String>,
        oppositeSex: Boolean,
    ): StageEval {
        if (specialRole != null) {
            return evaluateSpecialStage(currentStage, metrics.total, specialRole)
        }

        // Preserve non-friendship native stages if somehow present without specialRole.
        if (currentStage.path != RelationPath.NONE && currentStage.path != RelationPath.FRIENDSHIP) {
            return StageEval(currentStage)
        }

        val entryOffset = when {
            "likefriends" in ownerTraits -> LIKE_FRIENDS_OFFSET
            "cautiousfriends" in ownerTraits -> CAUTIOUS_FRIENDS_OFFSET
            else -> 0
        }
        val sincereOffset = if ("sincere" in ownerTraits) SINCERE_THRESHOLD_OFFSET else 0
        val total = metrics.total
        val favor = metrics.favor

        return when (currentStage) {
            RelationStage.NONE -> {
                val threshold = (if (oppositeSex) ENTRY_OPPOSITE_SEX_THRESHOLD else ENTRY_SAME_SEX_THRESHOLD) +
                    entryOffset + sincereOffset
                if (total > threshold) {
                    val promoted = if (oppositeSex) RelationStage.OPPOSITE_SEX_FRIEND else RelationStage.FRIEND
                    StageEval(promoted, promoted = true)
                } else {
                    StageEval(RelationStage.NONE)
                }
            }

            RelationStage.FRIEND -> when {
                favor > GOOD_FRIEND_FAVOR_MIN && total > GOOD_FRIEND_TOTAL_THRESHOLD + sincereOffset ->
                    StageEval(RelationStage.GOOD_FRIEND, promoted = true)
                total < DEMOTE_FRIEND_THRESHOLD ->
                    StageEval(RelationStage.NONE, demoted = true)
                else -> StageEval(RelationStage.FRIEND)
            }

            RelationStage.OPPOSITE_SEX_FRIEND -> when {
                favor > GOOD_FRIEND_FAVOR_MIN && total > GOOD_FRIEND_TOTAL_THRESHOLD + sincereOffset ->
                    StageEval(RelationStage.OPPOSITE_SEX_GOOD_FRIEND, promoted = true)
                total < DEMOTE_FRIEND_THRESHOLD ->
                    StageEval(RelationStage.NONE, demoted = true)
                else -> StageEval(RelationStage.OPPOSITE_SEX_FRIEND)
            }

            RelationStage.GOOD_FRIEND -> when {
                favor > BEST_FRIEND_FAVOR_MIN && total > BEST_FRIEND_TOTAL_THRESHOLD + sincereOffset ->
                    StageEval(RelationStage.BEST_FRIEND, promoted = true)
                total < DEMOTE_GOOD_FRIEND_SAME_SEX_THRESHOLD ->
                    StageEval(RelationStage.FRIEND, demoted = true)
                else -> StageEval(RelationStage.GOOD_FRIEND)
            }

            RelationStage.OPPOSITE_SEX_GOOD_FRIEND -> when {
                favor > BEST_FRIEND_FAVOR_MIN && total > BEST_FRIEND_TOTAL_THRESHOLD + sincereOffset ->
                    StageEval(RelationStage.OPPOSITE_SEX_BEST_FRIEND, promoted = true)
                total < DEMOTE_GOOD_FRIEND_OPPOSITE_SEX_THRESHOLD ->
                    StageEval(RelationStage.OPPOSITE_SEX_FRIEND, demoted = true)
                else -> StageEval(RelationStage.OPPOSITE_SEX_GOOD_FRIEND)
            }

            RelationStage.BEST_FRIEND -> when {
                total < DEMOTE_BEST_FRIEND_THRESHOLD ->
                    StageEval(RelationStage.GOOD_FRIEND, demoted = true)
                else -> StageEval(RelationStage.BEST_FRIEND)
            }

            RelationStage.OPPOSITE_SEX_BEST_FRIEND -> when {
                total < DEMOTE_BEST_FRIEND_THRESHOLD ->
                    StageEval(RelationStage.OPPOSITE_SEX_GOOD_FRIEND, demoted = true)
                else -> StageEval(RelationStage.OPPOSITE_SEX_BEST_FRIEND)
            }

            else -> StageEval(currentStage)
        }
    }

    private fun evaluateSpecialStage(
        currentStage: RelationStage,
        total: Int,
        specialRole: SpecialRelationType,
    ): StageEval = when (specialRole) {
        SpecialRelationType.SWORN_BOND -> {
            val next = when {
                total >= 2500 || currentStage == RelationStage.BEST_BROTHER -> RelationStage.BEST_BROTHER
                total >= 1600 || currentStage == RelationStage.GOOD_BROTHER -> RelationStage.GOOD_BROTHER
                else -> RelationStage.BROTHER
            }
            StageEval(
                stage = next,
                promoted = next.ordinal > currentStage.ordinal && currentStage.path == RelationPath.SWORN_BROTHERHOOD,
            )
        }
        SpecialRelationType.BELOVED -> StageEval(RelationStage.GIRLFRIEND)
        SpecialRelationType.LOVER -> StageEval(RelationStage.LOVER)
        SpecialRelationType.SPOUSE -> {
            val next = when {
                currentStage == RelationStage.LOVE_UNTIL_DEATH || total >= 2500 -> RelationStage.LOVE_UNTIL_DEATH
                currentStage == RelationStage.SOULMATE || total >= 1600 -> RelationStage.SOULMATE
                else -> RelationStage.COUPLE
            }
            StageEval(stage = next)
        }
        SpecialRelationType.FATHER,
        SpecialRelationType.MOTHER,
        SpecialRelationType.CHILD,
        SpecialRelationType.BROTHER,
        SpecialRelationType.SISTER,
        -> {
            val next = when (currentStage) {
                RelationStage.SAME_BLOOD_BEST, RelationStage.SAME_BLOOD_BETTER, RelationStage.SAME_BLOOD -> currentStage
                else -> RelationStage.SAME_BLOOD
            }
            StageEval(stage = next)
        }
    }

    private fun computeRespectGain(
        actor: HeroSnapshot,
        target: HeroSnapshot,
        actorTraits: Set<String>,
    ): Int {
        var gain = 0
        val targetLeadership = target.stats.leadership
        val actorLeadership = actor.stats.leadership
        if (targetLeadership > actorLeadership + 5 || target.merit > actor.merit + 200) {
            gain += 6
        } else if (targetLeadership >= actorLeadership) {
            gain += 3
        }
        if ("appreciate" in actorTraits) gain += 3
        else if ("proud" in actorTraits) gain = (gain / 2)
        return gain.coerceIn(0, 12)
    }

    private fun computeApprovalGain(
        actor: HeroSnapshot,
        target: HeroSnapshot,
        actorTraits: Set<String>,
        targetTraits: Set<String>,
        baseCompat: Int,
    ): Int {
        var gain = 0
        val sharedHobbies = actorTraits.count { it in hobbyTraits && it in targetTraits }
        if (sharedHobbies > 0) gain += minOf(6, sharedHobbies * 3)
        if (actor.factionId != null && actor.factionId == target.factionId) gain += 2
        if (baseCompat >= 10) gain += 3
        if ("persistent" in actorTraits) gain += 2
        else if ("free" in actorTraits) gain = (gain / 2)
        return gain.coerceIn(0, 12)
    }

    private fun computeGratitudeGain(
        actor: HeroSnapshot,
        target: HeroSnapshot,
        actorTraits: Set<String>,
    ): Int {
        var gain = 0
        if (actor.cityId != null && actor.cityId == target.cityId) gain += 2
        if (actor.factionId != null && actor.factionId == target.factionId) gain += 2
        if ("grate" in actorTraits) gain += 3
        else if ("indifferent" in actorTraits) gain = (gain / 2)
        return gain.coerceIn(0, 8)
    }

    private fun distributePositivePoints(
        targetTotal: Int,
        favorCap: Int,
        caps: TraitCaps,
        minFavor: Int,
    ): RelationMetrics {
        val initialFavor = minOf(minFavor, favorCap, targetTotal)
        var remaining = (targetTotal - initialFavor).coerceAtLeast(0)
        val respect = minOf(caps.respectCap, remaining / 2)
        remaining -= respect
        val approval = minOf(caps.approvalCap, remaining)
        remaining -= approval
        val gratitude = minOf(caps.gratitudeCap, remaining)
        remaining -= gratitude
        // Place any leftover into respect/favor within cap so total matches targetTotal when caps allow.
        val extraRespect = minOf(caps.respectCap - respect, remaining)
        remaining -= extraRespect
        val extraFavor = if (favorCap == Int.MAX_VALUE) remaining else minOf((favorCap - initialFavor).coerceAtLeast(0), remaining)
        remaining -= extraFavor
        // If even caps are tight (e.g. Proud+Indifferent+Free seeded at level 4), keep total consistent by letting favor absorb remainder.
        val favor = initialFavor + extraFavor + remaining
        return RelationMetrics(
            favor = favor,
            respect = respect + extraRespect,
            gratitude = gratitude,
            approval = approval,
        )
    }

    private fun clampPositiveMetric(current: Int, delta: Int, cap: Int, floor: Int): Int {
        if (delta == 0) return current
        val raw = current + delta
        return if (delta > 0) {
            val effectiveCap = maxOf(cap, current)
            minOf(raw, effectiveCap)
        } else {
            maxOf(raw, floor)
        }
    }
}

internal fun SpecialRelationType.defaultStage(): RelationStage = when (this) {
    SpecialRelationType.SWORN_BOND -> RelationStage.BROTHER
    SpecialRelationType.BELOVED -> RelationStage.GIRLFRIEND
    SpecialRelationType.LOVER -> RelationStage.LOVER
    SpecialRelationType.SPOUSE -> RelationStage.COUPLE
    SpecialRelationType.FATHER,
    SpecialRelationType.MOTHER,
    SpecialRelationType.CHILD,
    SpecialRelationType.BROTHER,
    SpecialRelationType.SISTER,
    -> RelationStage.SAME_BLOOD
}

internal fun parseLegacySpecialRelationOrNull(raw: String): SpecialRelationType? = when (raw) {
    "SWORN_SIBLING", "SWORN_BOND" -> SpecialRelationType.SWORN_BOND
    "PARENT", "FATHER" -> SpecialRelationType.FATHER
    "MOTHER" -> SpecialRelationType.MOTHER
    "CHILD", "CHILDREN" -> SpecialRelationType.CHILD
    "SIBLING", "BROTHER" -> SpecialRelationType.BROTHER
    "SISTER" -> SpecialRelationType.SISTER
    "BELOVED" -> SpecialRelationType.BELOVED
    "LOVER" -> SpecialRelationType.LOVER
    "SPOUSE" -> SpecialRelationType.SPOUSE
    else -> null
}
