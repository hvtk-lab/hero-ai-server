package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.infra.database.entity.HeroIdentityAliasEntity

enum class IdentityQuarantineReason {
    SELF_MAPPING,
    DUPLICATE_HISTORICAL,
    DUPLICATE_RUNTIME,
    CHAIN_OR_CYCLE,
    BOTH_ENDPOINTS_ACTIVE,
}

data class QuarantinedIdentityAlias(
    val historicalId: String,
    val runtimeId: String,
    val reason: IdentityQuarantineReason,
)

/**
 * Immutable, transaction-local native hero identity resolver built once per `(campaignKey, cutoffDay)` (M2 F1, D2/D6).
 *
 * Maps verified native `historicalId -> runtimeId` replacements uniformly across all heroes in the campaign
 * (player and NPC alike). Non-aliased heroes are an O(1) identity no-op. Any semantic anomaly (self-map,
 * duplicate source/target, chain/cycle, or both endpoints simultaneously active) is deterministically
 * quarantined independent of input order without corrupting valid aliases in the same snapshot.
 */
class HeroIdentityResolver private constructor(
    private val historicalToRuntime: Map<String, String>,
    private val runtimeToHistorical: Map<String, String>,
    val receivedCount: Int,
    val quarantined: List<QuarantinedIdentityAlias>,
    val activeRosterKnown: Boolean,
    val coverageStatus: EvidenceCoverageStatus?,
) {
    private val quarantinedIds: Set<String> = buildSet {
        for (q in quarantined) {
            add(q.historicalId)
            add(q.runtimeId)
        }
    }

    val isEmpty: Boolean get() = historicalToRuntime.isEmpty()
    val appliedCount: Int get() = historicalToRuntime.size

    /**
     * True when alias mappings are confirmed for gameplay writes at the current cutoff (M2 F1 R2):
     * requires a known active roster and, whenever any alias is active, confirmed `PRESENT` coverage
     * (never stale aliases retained across an `UNAVAILABLE` read).
     */
    val isWriteConfirmed: Boolean
        get() = activeRosterKnown && (isEmpty || coverageStatus == EvidenceCoverageStatus.PRESENT)

    fun canonicalId(id: String): String = historicalToRuntime[id] ?: id

    fun canonicalId(id: HeroId): HeroId {
        val resolved = historicalToRuntime[id.value] ?: return id
        return HeroId(resolved)
    }

    fun historicalIdFor(runtimeId: String): String? = runtimeToHistorical[runtimeId]

    fun allKnownIds(id: String): Set<String> {
        val canonical = canonicalId(id)
        val historical = runtimeToHistorical[canonical] ?: return setOf(canonical)
        return linkedSetOf(canonical, historical)
    }

    fun isSamePerson(a: String, b: String): Boolean = canonicalId(a) == canonicalId(b)

    fun isQuarantined(id: String): Boolean = id in quarantinedIds

    companion object {
        val EMPTY = HeroIdentityResolver(emptyMap(), emptyMap(), 0, emptyList(), activeRosterKnown = true, coverageStatus = null)

        fun fromEntities(
            aliases: List<HeroIdentityAliasEntity>,
            activeHeroIds: Set<String>?,
            coverageStatus: EvidenceCoverageStatus? = EvidenceCoverageStatus.PRESENT,
        ): HeroIdentityResolver {
            if (aliases.isEmpty()) {
                return if (activeHeroIds != null && coverageStatus == null) EMPTY else HeroIdentityResolver(
                    emptyMap(), emptyMap(), 0, emptyList(),
                    activeRosterKnown = activeHeroIds != null,
                    coverageStatus = coverageStatus,
                )
            }
            return fromPairs(aliases.map { it.historicalId to it.runtimeId }, activeHeroIds, coverageStatus)
        }

        fun fromPairs(
            rawPairs: Collection<Pair<String, String>>,
            activeHeroIds: Set<String>? = emptySet(),
            coverageStatus: EvidenceCoverageStatus? = EvidenceCoverageStatus.PRESENT,
        ): HeroIdentityResolver {
            val rosterKnown = activeHeroIds != null
            if (rawPairs.isEmpty()) {
                return if (rosterKnown && coverageStatus == null) EMPTY else HeroIdentityResolver(
                    emptyMap(), emptyMap(), 0, emptyList(),
                    activeRosterKnown = rosterKnown,
                    coverageStatus = coverageStatus,
                )
            }

            // Deduplicate and sort deterministically so outcomes never depend on map/DB order.
            val unique = rawPairs
                .map { it.first.trim() to it.second.trim() }
                .filter { it.first.isNotEmpty() && it.second.isNotEmpty() }
                .distinct()
                .sortedWith(compareBy({ it.first }, { it.second }))
            if (unique.isEmpty()) {
                return if (rosterKnown && coverageStatus == null) EMPTY else HeroIdentityResolver(
                    emptyMap(), emptyMap(), 0, emptyList(),
                    activeRosterKnown = rosterKnown,
                    coverageStatus = coverageStatus,
                )
            }

            val byHistorical = linkedMapOf<String, MutableList<String>>()
            val byRuntime = linkedMapOf<String, MutableList<String>>()
            for ((h, r) in unique) {
                byHistorical.getOrPut(h) { mutableListOf() }.add(r)
                byRuntime.getOrPut(r) { mutableListOf() }.add(h)
            }

            val allHistoricals = byHistorical.keys
            val allRuntimes = byRuntime.keys
            val validH2R = linkedMapOf<String, String>()
            val validR2H = linkedMapOf<String, String>()
            val quarantined = mutableListOf<QuarantinedIdentityAlias>()

            for ((h, r) in unique) {
                val reason = when {
                    h == r -> IdentityQuarantineReason.SELF_MAPPING
                    (byHistorical[h]?.size ?: 0) > 1 -> IdentityQuarantineReason.DUPLICATE_HISTORICAL
                    (byRuntime[r]?.size ?: 0) > 1 -> IdentityQuarantineReason.DUPLICATE_RUNTIME
                    h in allRuntimes || r in allHistoricals -> IdentityQuarantineReason.CHAIN_OR_CYCLE
                    activeHeroIds != null && activeHeroIds.isNotEmpty() && h in activeHeroIds && r in activeHeroIds ->
                        IdentityQuarantineReason.BOTH_ENDPOINTS_ACTIVE
                    else -> null
                }
                if (reason != null) {
                    quarantined += QuarantinedIdentityAlias(h, r, reason)
                } else {
                    validH2R[h] = r
                    validR2H[r] = h
                }
            }

            return HeroIdentityResolver(
                historicalToRuntime = validH2R,
                runtimeToHistorical = validR2H,
                receivedCount = unique.size,
                quarantined = quarantined,
                activeRosterKnown = rosterKnown,
                coverageStatus = coverageStatus,
            )
        }
    }
}
