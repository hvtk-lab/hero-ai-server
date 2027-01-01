package io.github.hvtklab.heroai.server.infra.database

import androidx.room3.ColumnTypeConverter
import io.github.hvtklab.heroai.contract.social.lookup.LookupPartnerStatus
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.server.domain.social.model.FamilyCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.FamilyEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationCoverageStatus
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEdgeRole
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSlot
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationEvidenceSource
import io.github.hvtklab.heroai.server.domain.social.model.OrganizationScope
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationSource
import io.github.hvtklab.heroai.server.domain.social.model.SpecialRelationStatus

internal class RelationTypeConverters {
    @ColumnTypeConverter
    fun fromRelationStage(value: RelationStage): String = value.name

    @ColumnTypeConverter
    fun toRelationStage(raw: String): RelationStage = RelationStage.valueOf(raw)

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

    @ColumnTypeConverter
    fun fromFamilyEvidenceSource(value: FamilyEvidenceSource): String = value.name

    @ColumnTypeConverter
    fun toFamilyEvidenceSource(raw: String): FamilyEvidenceSource = FamilyEvidenceSource.valueOf(raw)

    @ColumnTypeConverter
    fun fromFamilyEvidenceSlot(value: FamilyEvidenceSlot): String = value.name

    @ColumnTypeConverter
    fun toFamilyEvidenceSlot(raw: String): FamilyEvidenceSlot = FamilyEvidenceSlot.valueOf(raw)

    @ColumnTypeConverter
    fun fromFamilyCoverageStatus(value: FamilyCoverageStatus): String = value.name

    @ColumnTypeConverter
    fun toFamilyCoverageStatus(raw: String): FamilyCoverageStatus = FamilyCoverageStatus.valueOf(raw)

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
    fun fromOrganizationCoverageStatus(value: OrganizationCoverageStatus): String = value.name

    @ColumnTypeConverter
    fun toOrganizationCoverageStatus(raw: String): OrganizationCoverageStatus = OrganizationCoverageStatus.valueOf(raw)

    @ColumnTypeConverter
    fun fromOrganizationEdgeRole(value: OrganizationEdgeRole): String = value.name

    @ColumnTypeConverter
    fun toOrganizationEdgeRole(raw: String): OrganizationEdgeRole = OrganizationEdgeRole.valueOf(raw)

    @ColumnTypeConverter
    fun fromLookupPartnerStatus(value: LookupPartnerStatus): String = value.name

    @ColumnTypeConverter
    fun toLookupPartnerStatus(raw: String): LookupPartnerStatus = LookupPartnerStatus.valueOf(raw)
}
