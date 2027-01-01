package io.github.hvtklab.heroai.server.infra.database

import androidx.room3.ColumnTypeConverter
import io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.BondEvidenceType
import io.github.hvtklab.heroai.server.domain.social.model.EvidenceCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationScope
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus

internal class RelationTypeConverters {
    @ColumnTypeConverter
    fun fromRelationStage(value: RelationStage): String = value.name

    @ColumnTypeConverter
    fun toRelationStage(raw: String): RelationStage = RelationStage.valueOf(raw)

    @ColumnTypeConverter
    fun fromBondType(value: BondType): String = value.name

    @ColumnTypeConverter
    fun toBondType(raw: String): BondType = BondType.valueOf(raw)

    @ColumnTypeConverter
    fun fromBondEvidenceType(value: BondEvidenceType): String = value.name

    @ColumnTypeConverter
    fun toBondEvidenceType(raw: String): BondEvidenceType = BondEvidenceType.valueOf(raw)

    @ColumnTypeConverter
    fun fromBondEvidenceSource(value: BondEvidenceSource): String = value.name

    @ColumnTypeConverter
    fun toBondEvidenceSource(raw: String): BondEvidenceSource = BondEvidenceSource.valueOf(raw)

    @ColumnTypeConverter
    fun fromBondEvidenceSlot(value: BondEvidenceSlot): String = value.name

    @ColumnTypeConverter
    fun toBondEvidenceSlot(raw: String): BondEvidenceSlot = BondEvidenceSlot.valueOf(raw)

    @ColumnTypeConverter
    fun fromSocialBondStatus(value: SocialBondStatus): String = value.name

    @ColumnTypeConverter
    fun toSocialBondStatus(raw: String): SocialBondStatus = SocialBondStatus.valueOf(raw)

    @ColumnTypeConverter
    fun fromSocialBondSource(value: SocialBondSource): String = value.name

    @ColumnTypeConverter
    fun toSocialBondSource(raw: String): SocialBondSource = SocialBondSource.valueOf(raw)

    @ColumnTypeConverter
    fun fromSocialBondEndReason(value: SocialBondEndReason): String = value.name

    @ColumnTypeConverter
    fun toSocialBondEndReason(raw: String): SocialBondEndReason = SocialBondEndReason.valueOf(raw)

    @ColumnTypeConverter
    fun fromEvidenceCoverageStatus(value: EvidenceCoverageStatus): String = value.name

    @ColumnTypeConverter
    fun toEvidenceCoverageStatus(raw: String): EvidenceCoverageStatus = EvidenceCoverageStatus.valueOf(raw)

    @ColumnTypeConverter
    fun fromFamilyEvidenceSource(value: FamilyEvidenceSource): String = value.name

    @ColumnTypeConverter
    fun toFamilyEvidenceSource(raw: String): FamilyEvidenceSource = FamilyEvidenceSource.valueOf(raw)

    @ColumnTypeConverter
    fun fromFamilyEvidenceSlot(value: FamilyEvidenceSlot): String = value.name

    @ColumnTypeConverter
    fun toFamilyEvidenceSlot(raw: String): FamilyEvidenceSlot = FamilyEvidenceSlot.valueOf(raw)

    @ColumnTypeConverter
    fun fromFamilyEdgeRole(value: FamilyEdgeRole): String = value.name

    @ColumnTypeConverter
    fun toFamilyEdgeRole(raw: String): FamilyEdgeRole = FamilyEdgeRole.valueOf(raw)

    @ColumnTypeConverter
    fun fromOrganizationScope(value: OrganizationScope): String = value.name

    @ColumnTypeConverter
    fun toOrganizationScope(raw: String): OrganizationScope = OrganizationScope.valueOf(raw)

    @ColumnTypeConverter
    fun fromOrganizationEvidenceSource(value: OrganizationEvidenceSource): String = value.name

    @ColumnTypeConverter
    fun toOrganizationEvidenceSource(raw: String): OrganizationEvidenceSource = OrganizationEvidenceSource.valueOf(raw)

    @ColumnTypeConverter
    fun fromOrganizationEvidenceSlot(value: OrganizationEvidenceSlot): String = value.name

    @ColumnTypeConverter
    fun toOrganizationEvidenceSlot(raw: String): OrganizationEvidenceSlot = OrganizationEvidenceSlot.valueOf(raw)

    @ColumnTypeConverter
    fun fromOrganizationEdgeRole(value: OrganizationEdgeRole): String = value.name

    @ColumnTypeConverter
    fun toOrganizationEdgeRole(raw: String): OrganizationEdgeRole = OrganizationEdgeRole.valueOf(raw)

    @ColumnTypeConverter
    fun fromLookupPartnerStatus(value: LookupPartnerStatus): String = value.name

    @ColumnTypeConverter
    fun toLookupPartnerStatus(raw: String): LookupPartnerStatus = LookupPartnerStatus.valueOf(raw)
}
