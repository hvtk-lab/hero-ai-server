package io.github.hvtklab.heroai.server.domain.social

import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.PreparedFamilyEvidence
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.ProposalDecisionHandler
import io.github.hvtklab.heroai.server.domain.social.feature.rivalry.LoveRivalDecisionHandler
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.PlayerDecisionResult
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import io.github.hvtklab.heroai.server.logging.DiagLog
import kotlin.random.Random
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import org.slf4j.Logger

@OptIn(ExperimentalUuidApi::class)
class PlayerDecisionProcessor(
    private val random: Random = Random.Default,
    private val maxSwornSiblings: Int = SocialSettings.DEFAULT_MAX_SWORN_SIBLINGS,
    private val nextCommandId: () -> CommandId = { CommandId("cmd-${Uuid.generateV7()}") },
    settings: SocialSettings? = null,
    private val log: Logger = DiagLog.social,
) {
    private val proposals = ProposalDecisionHandler(settings?.maxSwornSiblings ?: maxSwornSiblings, nextCommandId, log)
    private val rivals = LoveRivalDecisionHandler(random, nextCommandId, log)

    internal fun withSettings(snapshot: SocialSettings) =
        PlayerDecisionProcessor(random, maxSwornSiblings, nextCommandId, snapshot, log)

    fun process(
        context: PendingChoiceContext,
        choiceIndex: Int,
        playerHeroId: HeroId,
        relationships: Map<HeroPair, Relationship>,
        gameDay: Int,
        monthIndex: Int,
        liveHeroIds: Set<HeroId>? = null,
        familyEvidence: PreparedFamilyEvidence? = null,
        directBloodRelative: Boolean = false,
        audit: (String) -> Unit = log::info,
    ): PlayerDecisionResult = when (context) {
        is PendingChoiceContext.Proposal -> {
            if (choiceIndex !in 0..1) {
                PlayerDecisionResult(resolved = false)
            } else {
                proposals.resolve(
                    context = context,
                    accepted = choiceIndex == 0,
                    playerHeroId = playerHeroId,
                    relationships = relationships,
                    gameDay = gameDay,
                    monthIndex = monthIndex,
                    liveHeroIds = liveHeroIds,
                    familyEvidence = familyEvidence,
                    directBloodRelative = directBloodRelative,
                    audit = audit,
                )
            }
        }

        is PendingChoiceContext.LoveRival -> {
            if (choiceIndex !in 0..3) {
                PlayerDecisionResult(resolved = false)
            } else {
                rivals.resolve(
                    context = context,
                    choiceIndex = choiceIndex,
                    playerHeroId = playerHeroId,
                    relationships = relationships,
                    gameDay = gameDay,
                    monthIndex = monthIndex,
                    familyEvidence = familyEvidence,
                    directBloodRelative = directBloodRelative,
                    audit = audit,
                )
            }
        }
    }
}
