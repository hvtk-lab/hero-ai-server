package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.social.model.BondType

/** Origin of directed bond evidence observations (`#81`). Simulation and legacy rows never enter as LIVE. */
enum class BondEvidenceSource {
    LIVE,
}

/** Independent observation slot captured for one `(owner_id, source)` in `bond_evidence_*` (`#81`, D17). */
enum class BondEvidenceSlot {
    SWORN,
    ROMANCE,
    SPOUSE,
}

/** Lifecycle status of a canonical-pair episode in `social_bonds` (`#81`, D16). */
enum class SocialBondStatus {
    ACTIVE,
    ENDED,
    UNVERIFIED,
}

/** Provenance of a canonical-pair episode in `social_bonds` (`#81`). */
enum class SocialBondSource {
    NATIVE,
    SIMULATION,
    LEGACY,
}

/** Reason a canonical social bond episode ended; distinct from `is_reverted` (save-load rewind only). */
enum class SocialBondEndReason {
    PARTNER_DIED,
    DIVORCED,
    SUPERSEDED,
    REVOKED_KINSHIP,
}

/** Canonical conflict-resolution priority: `SPOUSE > BELOVED > LOVER > SWORN_BOND` (`#81`, D12). */
internal fun BondType.priorityRank(): Int = when (this) {
    BondType.SPOUSE -> 4
    BondType.BELOVED -> 3
    BondType.LOVER -> 2
    BondType.SWORN_BOND -> 1
}

internal val BondType.isRomantic: Boolean
    get() = this == BondType.BELOVED || this == BondType.LOVER || this == BondType.SPOUSE

internal val BondType.isProtectedFromDecay: Boolean
    get() = this == BondType.SPOUSE || this == BondType.SWORN_BOND

/**
 * Legacy-only decoder for retired `SpecialRelationType` tokens found in historical journal entries,
 * stored command payloads, or Room v12 → v13 migration (`#81`, B12). Never exposed on active wire.
 */
internal object LegacySpecialRelationDecoder {
    private val bloodTokens = setOf(
        "FATHER",
        "MOTHER",
        "CHILD",
        "CHILDREN",
        "PARENT",
        "BROTHER",
        "SISTER",
        "SIBLING",
    )

    fun isBloodToken(raw: String): Boolean = raw.trim().uppercase() in bloodTokens

    fun decodeBondOrNull(raw: String): BondType? = when (raw.trim().uppercase()) {
        "SWORN_SIBLING", "SWORN_BOND" -> BondType.SWORN_BOND
        "BELOVED" -> BondType.BELOVED
        "LOVER" -> BondType.LOVER
        "SPOUSE" -> BondType.SPOUSE
        else -> null
    }
}
