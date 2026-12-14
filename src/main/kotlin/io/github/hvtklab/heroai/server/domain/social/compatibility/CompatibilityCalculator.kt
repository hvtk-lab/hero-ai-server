package io.github.hvtklab.heroai.server.domain.social.compatibility

import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.server.domain.social.model.OfficerProficiencyClassifier
import io.github.hvtklab.heroai.server.domain.social.model.OfficerProfile
import kotlin.math.abs

object CompatibilityCalculator {
    private const val SHARED_HOBBY_MAX_BONUS = 18
    private const val MIN_SCORE = -100
    private const val MAX_SCORE = 100

    private val hobbyTraits: Set<String> = setOf(
        "likewine",
        "likeforce",
        "likewise",
        "likerule",
        "likebook",
        "likehorse",
        "likeweapon",
        "liketreasure",
        "curious",
        "appreciate",
    )

    /**
     * Evaluates static compatibility between two heroes based on officer profile, traits, and faction.
     *
     * Complexity: Time `O(T_a + T_b)`, Space `O(T_a + T_b)` where `T_a, T_b` are the trait counts of each hero.
     */
    fun evaluate(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
    ): CompatibilityEvaluation {
        val reasons = mutableListOf<CompatibilityReason>()
        val profileA = OfficerProficiencyClassifier.classify(heroA)
        val profileB = OfficerProficiencyClassifier.classify(heroB)

        evaluateOfficerCompatibility(profileA, profileB, reasons)
        evaluateTraits(heroA, heroB, profileA.tier, profileB.tier, reasons)

        val factionA = heroA.factionId
        if (factionA != null && factionA == heroB.factionId) {
            reasons += CompatibilityReason(
                code = CompatibilityReasonCode.SAME_FACTION,
                detail = factionA.value,
            )
        }

        val rawScore = reasons.sumOf { it.delta }
        return CompatibilityEvaluation(
            score = rawScore.coerceIn(MIN_SCORE, MAX_SCORE),
            reasons = reasons,
        )
    }

    private fun evaluateOfficerCompatibility(
        profileA: OfficerProfile,
        profileB: OfficerProfile,
        reasons: MutableList<CompatibilityReason>,
    ) {
        val tierDiff = abs(profileA.tier - profileB.tier)
        when {
            tierDiff <= 1 -> {
                val trackA = profileA.track
                val trackB = profileB.track
                when {
                    trackA.isComplementaryTo(trackB) -> {
                        reasons += CompatibilityReason(
                            code = CompatibilityReasonCode.COMPLEMENTARY_TRACK,
                            detail = "${trackA.name}:${trackB.name}",
                        )
                    }

                    trackA == trackB -> {
                        reasons += CompatibilityReason(
                            code = CompatibilityReasonCode.SAME_TRACK,
                            detail = trackA.name,
                        )
                    }

                    trackA.branch == trackB.branch -> {
                        reasons += CompatibilityReason(
                            code = CompatibilityReasonCode.SAME_BRANCH,
                            detail = trackA.branch.name,
                        )
                    }
                }
            }

            tierDiff == 2 -> {
                reasons += CompatibilityReason(code = CompatibilityReasonCode.TIER_GAP_MODERATE)
            }

            else -> {
                reasons += CompatibilityReason(code = CompatibilityReasonCode.TIER_GAP_LARGE)
            }
        }
    }

    /**
     * Complexity: Time `O(T_a + T_b)`, Space `O(T_a + T_b)` for hash-set trait normalization and lookup.
     */
    private fun evaluateTraits(
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        tierA: Int,
        tierB: Int,
        reasons: MutableList<CompatibilityReason>,
    ) {
        val traitsA = heroA.traits.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        val traitsB = heroB.traits.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

        var hobbyBonusTotal = 0
        for (trait in traitsA) {
            if (trait !in hobbyTraits || trait !in traitsB) continue
            val remaining = (SHARED_HOBBY_MAX_BONUS - hobbyBonusTotal).coerceAtLeast(0)
            val delta = minOf(CompatibilityReasonCode.SHARED_HOBBY.delta, remaining)
            if (delta > 0) {
                hobbyBonusTotal += delta
                reasons += CompatibilityReason(
                    code = CompatibilityReasonCode.SHARED_HOBBY,
                    delta = delta,
                    detail = trait,
                )
            }
        }

        if (("likewine" in traitsA && "hatewine" in traitsB) ||
            ("hatewine" in traitsA && "likewine" in traitsB)
        ) {
            reasons += CompatibilityReason(code = CompatibilityReasonCode.WINE_CLASH)
        }

        if ("proud" in traitsA && "proud" in traitsB) {
            reasons += CompatibilityReason(code = CompatibilityReasonCode.MUTUAL_PRIDE)
        }

        if (("jealous" in traitsA && tierB > tierA) ||
            ("jealous" in traitsB && tierA > tierB)
        ) {
            reasons += CompatibilityReason(code = CompatibilityReasonCode.JEALOUS_OF_HIGHER_TIER)
        }

        if ("indifferent" in traitsA || "indifferent" in traitsB) {
            reasons += CompatibilityReason(code = CompatibilityReasonCode.INDIFFERENT_TEMPERAMENT)
        }
    }
}
