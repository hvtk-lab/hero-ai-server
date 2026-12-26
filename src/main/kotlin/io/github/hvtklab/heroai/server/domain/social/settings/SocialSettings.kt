package io.github.hvtklab.heroai.server.domain.social.settings

import io.github.hvtklab.heroai.server.domain.social.scheduling.SocialSchedule
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.Serializable

@Serializable
enum class ConflictLevel(val multiplier: Double) {
    NONE(0.0),
    LOW(0.5),
    NORMAL(1.0),
    HIGH(1.5),
}

@Serializable
data class SocialSettings(
    val interactionsPerHeroPerYear: Int = SocialSchedule.DEFAULT_INTERACTIONS_PER_HERO_PER_YEAR,
    val socialIntervalDays: Int = SocialSchedule.DEFAULT_INTERVAL_DAYS,
    val maxSwornSiblings: Int = DEFAULT_MAX_SWORN_SIBLINGS,
    val maxRomanceAgeGap: Int = DEFAULT_ROMANCE_AGE_GAP,
    val annualDecayRatePercent: Int = DEFAULT_ANNUAL_DECAY_RATE_PERCENT,
    val conflictLevel: ConflictLevel = ConflictLevel.NORMAL,
    val allowPlayerSwornProposals: Boolean = true,
    val allowPlayerRomanceProposals: Boolean = true,
    val showNpcMilestoneNotifications: Boolean = true,
) {
    fun normalized(): SocialSettings = copy(
        interactionsPerHeroPerYear = interactionsPerHeroPerYear.coerceIn(MIN_INTERACTIONS_PER_YEAR, MAX_INTERACTIONS_PER_YEAR),
        socialIntervalDays = socialIntervalDays.coerceIn(MIN_INTERVAL_DAYS, MAX_INTERVAL_DAYS),
        maxSwornSiblings = maxSwornSiblings.coerceIn(MIN_SWORN_SIBLINGS, MAX_SWORN_SIBLINGS),
        maxRomanceAgeGap = maxRomanceAgeGap.coerceIn(MIN_ROMANCE_AGE_GAP, MAX_ROMANCE_AGE_GAP),
        annualDecayRatePercent = annualDecayRatePercent.coerceIn(MIN_ANNUAL_DECAY_PERCENT, MAX_ANNUAL_DECAY_PERCENT),
    )

    companion object {
        const val DEFAULT_MAX_SWORN_SIBLINGS = 3
        const val DEFAULT_ROMANCE_AGE_GAP = 15
        const val DEFAULT_ANNUAL_DECAY_RATE_PERCENT = 5
        const val MIN_INTERACTIONS_PER_YEAR = 6
        const val MAX_INTERACTIONS_PER_YEAR = 30
        const val MIN_INTERVAL_DAYS = 3
        const val MAX_INTERVAL_DAYS = 30
        const val MIN_SWORN_SIBLINGS = 1
        const val MAX_SWORN_SIBLINGS = 10
        const val MIN_ROMANCE_AGE_GAP = 5
        const val MAX_ROMANCE_AGE_GAP = 50
        const val MIN_ANNUAL_DECAY_PERCENT = 0
        const val MAX_ANNUAL_DECAY_PERCENT = 20
    }
}

class SocialSettingsStore(initial: SocialSettings = SocialSettings()) {
    private val ref = AtomicReference(initial.normalized())

    fun current(): SocialSettings = ref.get()

    fun update(settings: SocialSettings): SocialSettings {
        val normalized = settings.normalized()
        ref.set(normalized)
        return normalized
    }
}
