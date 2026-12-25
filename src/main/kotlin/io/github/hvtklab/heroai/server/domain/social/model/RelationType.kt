package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.social.observation.NativePlayerRelationship

/**
 * Server-internal relationship category persisted by the legacy `relationships` table.
 * Wire messages use the three independent contract axes (`SpecialRelationType`, `RelationStage`, `RelationLevel`).
 */
enum class RelationType {
    HOSTILE,
    STRANGER,
    ACQUAINTED,
    FRIEND,
    SWORN_BOND,
    BROTHER,
    SISTER,
    CHILDREN,
    FATHER,
    MOTHER,
    BELOVED,
    LOVER,
    SPOUSE,
}

internal fun SpecialRelationType.toServerRelationType(): RelationType = when (this) {
    SpecialRelationType.FATHER -> RelationType.FATHER
    SpecialRelationType.MOTHER -> RelationType.MOTHER
    SpecialRelationType.CHILD -> RelationType.CHILDREN
    SpecialRelationType.BROTHER -> RelationType.BROTHER
    SpecialRelationType.SISTER -> RelationType.SISTER
    SpecialRelationType.SWORN_BOND -> RelationType.SWORN_BOND
    SpecialRelationType.BELOVED -> RelationType.BELOVED
    SpecialRelationType.LOVER -> RelationType.LOVER
    SpecialRelationType.SPOUSE -> RelationType.SPOUSE
}

internal fun RelationType.toSpecialRelationTypeOrNull(): SpecialRelationType? = when (this) {
    RelationType.FATHER -> SpecialRelationType.FATHER
    RelationType.MOTHER -> SpecialRelationType.MOTHER
    RelationType.CHILDREN -> SpecialRelationType.CHILD
    RelationType.BROTHER -> SpecialRelationType.BROTHER
    RelationType.SISTER -> SpecialRelationType.SISTER
    RelationType.SWORN_BOND -> SpecialRelationType.SWORN_BOND
    RelationType.BELOVED -> SpecialRelationType.BELOVED
    RelationType.LOVER -> SpecialRelationType.LOVER
    RelationType.SPOUSE -> SpecialRelationType.SPOUSE
    RelationType.HOSTILE,
    RelationType.STRANGER,
    RelationType.ACQUAINTED,
    RelationType.FRIEND,
    -> null
}

internal fun RelationType.toBondTypeOrNull(): BondType? = when (this) {
    RelationType.SWORN_BOND -> BondType.SWORN_BOND
    RelationType.BELOVED -> BondType.BELOVED
    RelationType.LOVER -> BondType.LOVER
    RelationType.SPOUSE -> BondType.SPOUSE
    RelationType.FATHER,
    RelationType.MOTHER,
    RelationType.CHILDREN,
    RelationType.BROTHER,
    RelationType.SISTER,
    RelationType.HOSTILE,
    RelationType.STRANGER,
    RelationType.ACQUAINTED,
    RelationType.FRIEND,
    -> null
}

internal fun NativePlayerRelationship.deriveServerRelationType(specialRole: SpecialRelationType?): RelationType {
    if (total < -50 || (level.level?.tier ?: 0) < 0) return RelationType.HOSTILE
    return when (stage.stage) {
        RelationStage.NONE -> {
            val sum = metrics.favor.toLong() + metrics.respect + metrics.gratitude + metrics.approval
            if (sum > 0) RelationType.ACQUAINTED else RelationType.STRANGER
        }
        RelationStage.FRIEND,
        RelationStage.OPPOSITE_SEX_FRIEND,
        RelationStage.GOOD_FRIEND,
        RelationStage.OPPOSITE_SEX_GOOD_FRIEND,
        RelationStage.BEST_FRIEND,
        RelationStage.OPPOSITE_SEX_BEST_FRIEND,
        -> RelationType.FRIEND
        RelationStage.BROTHER,
        RelationStage.GOOD_BROTHER,
        RelationStage.BEST_BROTHER,
        -> RelationType.SWORN_BOND
        RelationStage.GIRLFRIEND -> RelationType.BELOVED
        RelationStage.LOVER -> RelationType.LOVER
        RelationStage.COUPLE,
        RelationStage.SOULMATE,
        RelationStage.LOVE_UNTIL_DEATH,
        -> RelationType.SPOUSE
        RelationStage.SAME_BLOOD,
        RelationStage.SAME_BLOOD_BETTER,
        RelationStage.SAME_BLOOD_BEST,
        -> specialRole?.takeIf { it.isBloodRelative }?.toServerRelationType() ?: RelationType.FRIEND
        null -> specialRole?.toServerRelationType() ?: RelationType.STRANGER
    }
}
