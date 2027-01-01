package io.github.hvtklab.heroai.server.service

import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationMetrics
import io.github.hvtklab.heroai.server.domain.social.model.DirectionalStance
import io.github.hvtklab.heroai.server.domain.social.compatibility.DynamicCompatibility
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.infra.database.dao.SocialBondDao
import io.github.hvtklab.heroai.server.infra.database.entity.RelationshipEntity
import io.github.hvtklab.heroai.server.infra.database.entity.SocialBondEntity

internal fun RelationshipEntity.toRelationship(pair: HeroPair): Relationship = Relationship(
    pair = pair,
    aToB = DirectionalStance(
        metrics = RelationMetrics(
            favor = favor,
            respect = respect,
            gratitude = gratitude,
            approval = approval,
        ),
        stage = stageAToB,
    ),
    bToA = DirectionalStance(
        metrics = RelationMetrics(
            favor = favorBToA,
            respect = respectBToA,
            gratitude = gratitudeBToA,
            approval = approvalBToA,
        ),
        stage = stageBToA,
    ),
    compatibility = DynamicCompatibility(
        battle = battleCompat,
        social = socialCompat,
    ),
    lastInteractionDay = lastInteractionDay,
    cooldownUntilMonthIndex = cooldownUntilMonthIndex,
)

internal fun Relationship.toEntity(
    campaignKey: String,
    gameDay: Int,
): RelationshipEntity = RelationshipEntity(
    campaignKey = campaignKey,
    heroAId = pair.heroA.value,
    heroBId = pair.heroB.value,
    gameDay = gameDay,
    favor = aToB.metrics.favor,
    respect = aToB.metrics.respect,
    gratitude = aToB.metrics.gratitude,
    approval = aToB.metrics.approval,
    favorBToA = bToA.metrics.favor,
    respectBToA = bToA.metrics.respect,
    gratitudeBToA = bToA.metrics.gratitude,
    approvalBToA = bToA.metrics.approval,
    battleCompat = compatibility.battle,
    socialCompat = compatibility.social,
    stageAToB = aToB.stage,
    stageBToA = bToA.stage,
    lastInteractionDay = lastInteractionDay,
    cooldownUntilMonthIndex = cooldownUntilMonthIndex,
    isReverted = false,
)

internal suspend fun SocialBondDao.applyReconciliation(diff: SocialBondSyncDiff): List<SocialBondEntity> {
    for (ending in diff.endings) {
        markEnded(ending.id, ending.endReason, ending.endedDay)
    }
    for (confirmation in diff.confirmations) {
        markNativeConfirmed(confirmation.id, confirmation.confirmedDay)
    }
    if (diff.inserts.isEmpty()) return emptyList()
    return diff.inserts.zip(insertAll(diff.inserts)) { row, id -> row.copy(id = id) }
}
