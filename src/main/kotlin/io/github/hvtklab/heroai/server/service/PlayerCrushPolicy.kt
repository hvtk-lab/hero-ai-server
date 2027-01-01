package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.ProposalFamilyDecision
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind

/** Verdict for whether the player may hold or add a crush mark on a target hero. */
internal enum class PlayerCrushEligibility {
    /** Eligible to mark and retain; active for choice/rival evaluation. */
    ALLOWED,

    /** Confirmed prohibition (self, blocking special role, or confirmed prohibited kinship). */
    BLOCKED,

    /** Temporarily unresolvable (relevant kinship dispute or unreadable family graph): block new Mark, retain record, exclude from choices. */
    DEFERRED,
}

/**
 * Shared decision function for player crush eligibility across Lookup (`canMarkCrush`),
 * `setCrush`, roster DayTick sweep, and choice-only DayTick filtering (F6).
 */
internal object PlayerCrushPolicy {
    fun evaluate(
        playerHeroId: HeroId,
        targetHeroId: HeroId,
        hasBlockingSpecialRole: Boolean,
        preparedFamily: PreparedFamilyEvidence?,
        familyEvidenceAvailable: Boolean = true,
    ): PlayerCrushEligibility {
        if (playerHeroId == targetHeroId) return PlayerCrushEligibility.BLOCKED
        if (hasBlockingSpecialRole) return PlayerCrushEligibility.BLOCKED
        if (!familyEvidenceAvailable) return PlayerCrushEligibility.DEFERRED
        if (preparedFamily == null) return PlayerCrushEligibility.ALLOWED

        val verdict = preparedFamily.check(
            heroAId = playerHeroId,
            heroBId = targetHeroId,
            action = ProposalKind.CONFESS,
            directBloodRelative = false,
        )
        return when (verdict.decision) {
            ProposalFamilyDecision.BLOCKED_CONFIRMED_KINSHIP -> PlayerCrushEligibility.BLOCKED
            ProposalFamilyDecision.DEFERRED_RELEVANT_DISPUTE -> PlayerCrushEligibility.DEFERRED
            ProposalFamilyDecision.ALLOWED -> PlayerCrushEligibility.ALLOWED
        }
    }
}
