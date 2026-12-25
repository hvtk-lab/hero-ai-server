package io.github.hvtklab.heroai.server.infra.database

import io.github.hvtklab.heroai.server.domain.social.model.RelationType
import kotlin.test.Test
import kotlin.test.assertEquals

class RelationTypeConvertersTest {
    @Test
    fun parsesAllLegacyV1RelationTypeStringsAndV2Names() {
        val converters = RelationTypeConverters()
        assertEquals(RelationType.ACQUAINTED, converters.toRelationType("ACQUAINTANCE"))
        assertEquals(RelationType.FRIEND, converters.toRelationType("CLOSE_FRIEND"))
        assertEquals(RelationType.SWORN_BOND, converters.toRelationType("SWORN_SIBLING"))
        assertEquals(RelationType.FATHER, converters.toRelationType("PARENT"))
        assertEquals(RelationType.CHILDREN, converters.toRelationType("CHILD"))
        assertEquals(RelationType.BROTHER, converters.toRelationType("SIBLING"))
        assertEquals(RelationType.HOSTILE, converters.toRelationType("RIVAL"))

        for (type in RelationType.entries) {
            assertEquals(type, converters.toRelationType(converters.fromRelationType(type)))
        }
    }
}
