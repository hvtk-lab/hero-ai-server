package io.github.hvtklab.heroai.server.domain.social.settings

import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MonthlyMajorEventsProcessor
import io.github.hvtklab.heroai.server.domain.social.scheduling.SocialSchedule
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.Serializable

@Serializable
enum class ConflictLevel(val multiplier: Double) {
    LOW(0.5),
    NORMAL(1.0),
    HIGH(1.5),
}

@Serializable
data class SocialSettings(
    val interactionsPerHeroPerYear: Int = SocialSchedule.DEFAULT_INTERACTIONS_PER_HERO_PER_YEAR,
    val socialIntervalDays: Int = SocialSchedule.DEFAULT_INTERVAL_DAYS,
    val maxSwornSiblings: Int = MonthlyMajorEventsProcessor.DEFAULT_MAX_SWORN_SIBLINGS,
    val maxRomanceAgeGap: Int = MonthlyMajorEventsProcessor.MAX_ROMANCE_AGE_GAP,
    val annualDecayRatePercent: Int = MonthlyDecayProcessor.DEFAULT_ANNUAL_DECAY_RATE_PERCENT,
    val conflictLevel: ConflictLevel = ConflictLevel.NORMAL,
) {
    fun normalized(): SocialSettings = copy(
        interactionsPerHeroPerYear = interactionsPerHeroPerYear.coerceIn(MIN_INTERACTIONS_PER_YEAR, MAX_INTERACTIONS_PER_YEAR),
        socialIntervalDays = socialIntervalDays.coerceIn(MIN_INTERVAL_DAYS, MAX_INTERVAL_DAYS),
        maxSwornSiblings = maxSwornSiblings.coerceIn(MIN_SWORN_SIBLINGS, MAX_SWORN_SIBLINGS),
        maxRomanceAgeGap = maxRomanceAgeGap.coerceIn(MIN_ROMANCE_AGE_GAP, MAX_ROMANCE_AGE_GAP),
        annualDecayRatePercent = annualDecayRatePercent.coerceIn(MIN_ANNUAL_DECAY_PERCENT, MAX_ANNUAL_DECAY_PERCENT),
    )

    companion object {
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
