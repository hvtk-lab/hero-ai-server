package io.github.hvtklab.heroai.server.infra.database

import androidx.room3.ColumnTypeConverter
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.RelationType
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationSource
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationStatus

internal fun parseLegacyRelationType(raw: String): RelationType = when (raw) {
    "ACQUAINTANCE" -> RelationType.ACQUAINTED
    "CLOSE_FRIEND" -> RelationType.FRIEND
    "SWORN_SIBLING" -> RelationType.SWORN_BOND
    "PARENT" -> RelationType.FATHER
    "CHILD" -> RelationType.CHILDREN
    "SIBLING" -> RelationType.BROTHER
    "RIVAL" -> RelationType.HOSTILE
    else -> RelationType.valueOf(raw)
}

internal class RelationTypeConverters {
    @ColumnTypeConverter
    fun fromRelationType(value: RelationType): String = value.name

    @ColumnTypeConverter
    fun toRelationType(raw: String): RelationType = parseLegacyRelationType(raw)

    @ColumnTypeConverter
    fun fromSpecialRelationType(value: SpecialRelationType): String = value.name

    @ColumnTypeConverter
    fun toSpecialRelationType(raw: String): SpecialRelationType = SpecialRelationType.valueOf(raw)

    @ColumnTypeConverter
    fun fromSpecialRelationStatus(value: SpecialRelationStatus): String = value.name

    @ColumnTypeConverter
    fun toSpecialRelationStatus(raw: String): SpecialRelationStatus = SpecialRelationStatus.valueOf(raw)

    @ColumnTypeConverter
    fun fromSpecialRelationEndReason(value: SpecialRelationEndReason): String = value.name

    @ColumnTypeConverter
    fun toSpecialRelationEndReason(raw: String): SpecialRelationEndReason = SpecialRelationEndReason.valueOf(raw)

    @ColumnTypeConverter
    fun fromSpecialRelationSource(value: SpecialRelationSource): String = value.name

    @ColumnTypeConverter
    fun toSpecialRelationSource(raw: String): SpecialRelationSource = SpecialRelationSource.valueOf(raw)
}
