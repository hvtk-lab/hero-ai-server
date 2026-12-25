package io.github.hvtklab.heroai.server.infra.database

import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationSource
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationStatus
import io.github.hvtklab.heroai.server.domain.social.model.parseLegacySpecialRelationOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RelationTypeConvertersTest {
    @Test
    fun roundTripsThreeAxisEnumsAndParsesLegacyStoredCommandNames() {
        val converters = RelationTypeConverters()
        for (stage in RelationStage.entries) {
            assertEquals(stage, converters.toRelationStage(converters.fromRelationStage(stage)))
        }
        for (role in SpecialRelationType.entries) {
            assertEquals(role, converters.toSpecialRelationType(converters.fromSpecialRelationType(role)))
        }
        for (status in SpecialRelationStatus.entries) {
            assertEquals(status, converters.toSpecialRelationStatus(converters.fromSpecialRelationStatus(status)))
        }
        for (reason in SpecialRelationEndReason.entries) {
            assertEquals(reason, converters.toSpecialRelationEndReason(converters.fromSpecialRelationEndReason(reason)))
        }
        for (source in SpecialRelationSource.entries) {
            assertEquals(source, converters.toSpecialRelationSource(converters.fromSpecialRelationSource(source)))
        }

        assertEquals(SpecialRelationType.SWORN_BOND, parseLegacySpecialRelationOrNull("SWORN_SIBLING"))
        assertEquals(SpecialRelationType.FATHER, parseLegacySpecialRelationOrNull("PARENT"))
        assertEquals(SpecialRelationType.CHILD, parseLegacySpecialRelationOrNull("CHILDREN"))
        assertEquals(SpecialRelationType.BROTHER, parseLegacySpecialRelationOrNull("SIBLING"))
        assertNull(parseLegacySpecialRelationOrNull("FRIEND"))
        assertNull(parseLegacySpecialRelationOrNull("HOSTILE"))
    }
}
