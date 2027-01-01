package io.github.hvtklab.heroai.server.infra.database

import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.EvidenceCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.LegacySpecialRelationDecoder
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RelationTypeConvertersTest {
    @Test
    fun roundTripsThreeAxisEnumsAndDecodesLegacySpecialRelationTokens() {
        val converters = RelationTypeConverters()
        for (stage in RelationStage.entries) {
            assertEquals(stage, converters.toRelationStage(converters.fromRelationStage(stage)))
        }
        for (bond in BondType.entries) {
            assertEquals(bond, converters.toBondType(converters.fromBondType(bond)))
        }
        for (status in SocialBondStatus.entries) {
            assertEquals(status, converters.toSocialBondStatus(converters.fromSocialBondStatus(status)))
        }
        for (reason in SocialBondEndReason.entries) {
            assertEquals(reason, converters.toSocialBondEndReason(converters.fromSocialBondEndReason(reason)))
        }
        for (source in SocialBondSource.entries) {
            assertEquals(source, converters.toSocialBondSource(converters.fromSocialBondSource(source)))
        }
        for (source in BondEvidenceSource.entries) {
            assertEquals(source, converters.toBondEvidenceSource(converters.fromBondEvidenceSource(source)))
        }
        for (slot in BondEvidenceSlot.entries) {
            assertEquals(slot, converters.toBondEvidenceSlot(converters.fromBondEvidenceSlot(slot)))
        }
        for (coverage in EvidenceCoverageStatus.entries) {
            assertEquals(coverage, converters.toEvidenceCoverageStatus(converters.fromEvidenceCoverageStatus(coverage)))
        }

        assertEquals(BondType.SWORN_BOND, LegacySpecialRelationDecoder.decodeBondOrNull("SWORN_SIBLING"))
        assertEquals(BondType.SWORN_BOND, LegacySpecialRelationDecoder.decodeBondOrNull("SWORN_BOND"))
        assertEquals(BondType.BELOVED, LegacySpecialRelationDecoder.decodeBondOrNull("BELOVED"))
        assertEquals(BondType.LOVER, LegacySpecialRelationDecoder.decodeBondOrNull("LOVER"))
        assertEquals(BondType.SPOUSE, LegacySpecialRelationDecoder.decodeBondOrNull("SPOUSE"))
        assertTrue(LegacySpecialRelationDecoder.isBloodToken("FATHER"))
        assertTrue(LegacySpecialRelationDecoder.isBloodToken("PARENT"))
        assertTrue(LegacySpecialRelationDecoder.isBloodToken("CHILDREN"))
        assertTrue(LegacySpecialRelationDecoder.isBloodToken("SIBLING"))
        assertNull(LegacySpecialRelationDecoder.decodeBondOrNull("FATHER"))
        assertNull(LegacySpecialRelationDecoder.decodeBondOrNull("FRIEND"))
        assertNull(LegacySpecialRelationDecoder.decodeBondOrNull("HOSTILE"))
    }
}
