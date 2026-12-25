package io.github.hvtklab.heroai.server.infra.database

import androidx.room3.ColumnTypeConverter
import io.github.hvtklab.heroai.server.domain.social.model.RelationType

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
}
