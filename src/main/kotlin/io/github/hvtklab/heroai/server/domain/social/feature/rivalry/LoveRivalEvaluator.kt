package io.github.hvtklab.heroai.server.domain.social.feature.rivalry

import io.github.hvtklab.heroai.contract.command.PromptPlayerChoiceCommand
import io.github.hvtklab.heroai.contract.hero.HeroSnapshot
import io.github.hvtklab.heroai.contract.hero.HeroGender
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationPath
import io.github.hvtklab.heroai.contract.social.model.SpecialRelationType
import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.i18n.TextParam
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityCalculator
import io.github.hvtklab.heroai.server.domain.social.feature.milestone.MilestoneEligibility
import io.github.hvtklab.heroai.server.domain.social.model.BondRules
import io.github.hvtklab.heroai.server.domain.social.model.KinshipGraph
import io.github.hvtklab.heroai.server.domain.social.model.MonthlyRound
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.RivalContestEvaluation
import io.github.hvtklab.heroai.server.domain.social.model.RivalContestMode
import io.github.hvtklab.heroai.server.logging.DiagLog

internal object LoveRivalEvaluator {
    enum class Outcome { NO_RIVAL, ALREADY_PENDING, PROMPTED }

    fun intercept(
        round: MonthlyRound,
        suitor: HeroSnapshot,
        target: HeroSnapshot,
        relationship: Relationship,
        totalCompat: Int,
        isMarriageStep: Boolean,
    ): Outcome = with(round) {
        val playerHero = round.playerHero ?: return Outcome.NO_RIVAL
        val rivalAndCrush = when {
            isPlayerSharedCrush(target, playerHero, working, markedCrushes, kinshipGraph) ->
                suitor to target

            isPlayerSharedCrush(suitor, playerHero, working, markedCrushes, kinshipGraph) ->
                target to suitor

            else -> null
        }

        if (rivalAndCrush != null) {
            val (rival, crush) = rivalAndCrush
            val rivalKey = rival.heroId to crush.heroId
            if (rivalKey !in pendingRivalPairs) {
                val contest = evaluateRivalContest(playerHero, rival, heroes, working)
                val playerBaseCompat = CompatibilityCalculator.evaluate(playerHero, crush).score
                val playerPair = HeroPair.of(playerHero.heroId, crush.heroId)
                val playerCrushFavor = maxOf(
                    crush.nativePlayerMetrics.total,
                    working[playerPair]?.metrics?.total ?: 0,
                )
                val cmdId = nextCommandId()
                val cityId = rival.cityId ?: crush.cityId
                val cityName = cityId?.value ?: ""

                commands += PromptPlayerChoiceCommand(
                    commandId = cmdId,
                    title = LocalizedText(
                        templateKey = "social.rival.title",
                        params = mapOf("crush" to HeroParam(crush.heroId, crush.name)),
                        fallbackText = "Love Rival for ${crush.name}",
                    ),
                    description = LocalizedText(
                        templateKey = "social.rival.body",
                        params = mapOf(
                            "suitor" to HeroParam(rival.heroId, rival.name),
                            "crush" to HeroParam(crush.heroId, crush.name),
                        ),
                        fallbackText = "${rival.name} is pursuing ${crush.name}. How will you respond?",
                    ),
                    choices = listOf(
                        LocalizedText(
                            "social.rival.choice.let_decide",
                            params = mapOf("crush" to HeroParam(crush.heroId, crush.name)),
                            fallbackText = "Trust ${crush.name}'s heart",
                        ),
                        LocalizedText(
                            "social.rival.choice.contest",
                            params = mapOf("mode" to TextParam(contest.mode.name.lowercase())),
                            fallbackText = "Challenge in ${contest.modeLabel}",
                        ),
                        LocalizedText("social.rival.choice.bless", fallbackText = "Bless their union"),
                        LocalizedText(
                            "social.rival.choice.reject",
                            params = mapOf(
                                "suitor" to HeroParam(rival.heroId, rival.name),
                                "crush" to HeroParam(crush.heroId, crush.name),
                            ),
                            fallbackText = "Reject proposal",
                        ),
                    ),
                )
                pendingChoices += PendingChoiceContext.LoveRival(
                    commandId = cmdId,
                    suitorId = rival.heroId,
                    suitorName = rival.name,
                    crushId = crush.heroId,
                    crushName = crush.name,
                    cityId = cityId,
                    cityName = cityName,
                    isMarriage = isMarriageStep,
                    pairPoints = relationship.mutualPoints,
                    totalCompat = totalCompat,
                    contestMode = contest.mode,
                    contestModeLabel = contest.modeLabel,
                    playerContestScore = contest.playerContestScore,
                    suitorContestScore = contest.suitorContestScore,
                    playerBaseCompat = playerBaseCompat,
                    playerCrushFavor = playerCrushFavor,
                )
                pendingRivalPairs += rivalKey
                val nextCooldown = currentMonthIndex + BondRules.REJECTION_COOLDOWN_MONTHS
                working[relationship.pair] = relationship.copy(
                    cooldownUntilMonthIndex = nextCooldown,
                )
                modifiedPairs += relationship.pair
                log.info(
                    DiagLog.line(
                        "rival_prompt_queued",
                        "commandId" to cmdId.value,
                        "kind" to if (isMarriageStep) "MARRY" else "CONFESS",
                        "suitorId" to rival.heroId.value,
                        "suitorName" to rival.name,
                        "crushId" to crush.heroId.value,
                        "crushName" to crush.name,
                        "effPts" to relationship.mutualPoints,
                        "totalCompat" to totalCompat,
                        "contestMode" to contest.mode.name,
                        "playerScore" to contest.playerContestScore,
                        "suitorScore" to contest.suitorContestScore,
                        "cooldownUntilMonthIndex" to nextCooldown,
                        "involvesPlayer" to false,
                    ),
                )
                return Outcome.PROMPTED
            }
            log.info(
                DiagLog.line(
                    "milestone_blocked",
                    "milestone" to if (isMarriageStep) "MARRY" else "CONFESS",
                    "reason" to "rival_already_pending",
                    "pair" to "${relationship.pair.heroA.value}:${relationship.pair.heroB.value}",
                    "suitorId" to rival.heroId.value,
                    "crushId" to crush.heroId.value,
                    "involvesPlayer" to false,
                    "effPts" to relationship.mutualPoints,
                    "totalCompat" to totalCompat,
                    "cooldownUntilMonthIndex" to relationship.cooldownUntilMonthIndex,
                ),
            )
            return Outcome.ALREADY_PENDING
        }

        Outcome.NO_RIVAL
    }

    fun evaluateRivalContest(
        player: HeroSnapshot,
        suitor: HeroSnapshot,
        heroes: List<HeroSnapshot>,
        relationships: Map<HeroPair, Relationship>,
    ): RivalContestEvaluation {
        val stats = suitor.stats
        val peak = listOf(
            "leadership" to stats.leadership,
            "valor" to stats.valor,
            "intelligence" to stats.intelligence,
            "politics" to stats.politics,
            "charm" to stats.charm,
            "will" to stats.will,
        ).maxBy { it.second }

        return when (peak.first) {
            "intelligence", "politics" -> {
                val pScore = player.stats.intelligence * 4 + player.stats.politics * 2 + player.stats.charm * 2
                val sScore = suitor.stats.intelligence * 4 + suitor.stats.politics * 2 + suitor.stats.charm * 2
                RivalContestEvaluation(
                    mode = RivalContestMode.DEBATE,
                    modeLabel = "Debate",
                    playerContestScore = pScore,
                    suitorContestScore = sScore,
                )
            }

            "valor" -> {
                val pScore = player.stats.valor * 5 + player.stats.will * 2 + player.stats.charm
                val sScore = suitor.stats.valor * 5 + suitor.stats.will * 2 + suitor.stats.charm
                RivalContestEvaluation(
                    mode = RivalContestMode.DUEL,
                    modeLabel = "Duel",
                    playerContestScore = pScore,
                    suitorContestScore = sScore,
                )
            }

            else -> {
                val pTeam = topLeadershipAllies(player, heroes, relationships, count = 5)
                val sTeam = topLeadershipAllies(suitor, heroes, relationships, count = 5)
                val pScore = player.stats.leadership * 2 + pTeam.sumOf { it.stats.leadership }
                val sScore = suitor.stats.leadership * 2 + sTeam.sumOf { it.stats.leadership }
                RivalContestEvaluation(
                    mode = RivalContestMode.ARMY,
                    modeLabel = "5v5 Army Clash",
                    playerContestScore = pScore,
                    suitorContestScore = sScore,
                )
            }
        }
    }

    private fun topLeadershipAllies(
        leader: HeroSnapshot,
        heroes: List<HeroSnapshot>,
        relationships: Map<HeroPair, Relationship>,
        count: Int,
    ): List<HeroSnapshot> {
        val heroById = heroes.associateBy { it.heroId }
        val bonded = relationships.values
            .filter { it.pair.heroA == leader.heroId || it.pair.heroB == leader.heroId }
            .sortedByDescending { it.metrics.total }
            .mapNotNull { rel ->
                val otherId = if (rel.pair.heroA == leader.heroId) rel.pair.heroB else rel.pair.heroA
                heroById[otherId]
            }
            .distinctBy { it.heroId }

        if (bonded.size >= count || leader.factionId == null) {
            return bonded.sortedByDescending { it.stats.leadership }.take(count)
        }

        val seen = bonded.mapTo(hashSetOf()) { it.heroId }.apply { add(leader.heroId) }
        val factionPeers = heroes.filter { it.heroId !in seen && it.factionId == leader.factionId }
        return (bonded + factionPeers).sortedByDescending { it.stats.leadership }.take(count)
    }

    private fun isPlayerSharedCrush(
        target: HeroSnapshot,
        playerHero: HeroSnapshot,
        relationships: Map<HeroPair, Relationship>,
        markedCrushes: Set<HeroId>,
        kinshipGraph: KinshipGraph,
    ): Boolean {
        val pair = HeroPair.of(playerHero.heroId, target.heroId)
        val playerRel = relationships[pair]
        if (MilestoneEligibility.areBloodRelatives(playerHero, target, playerRel?.specialRole, playerRel, playerHero.heroId, kinshipGraph)) {
            return false
        }
        if (playerRel?.specialRole == SpecialRelationType.SWORN_BOND ||
            playerRel?.specialRole == SpecialRelationType.SPOUSE ||
            MilestoneEligibility.areAlreadyNativeSwornOrSpouse(playerHero, target, playerHero.heroId)
        ) {
            return false
        }
        if (target.heroId in markedCrushes || target.isPlayerCrush) return true
        if (playerHero.gender == HeroGender.UNKNOWN ||
            target.gender == HeroGender.UNKNOWN ||
            playerHero.gender == target.gender
        ) {
            return false
        }
        val nativeTotal = target.nativeSocial?.playerRelationship?.total ?: target.nativePlayerMetrics.total
        if (nativeTotal >= BondRules.CONFESSION_MIN_POINTS) return true
        val nativeSpecial = target.nativeSocial?.specialRelations?.get(playerHero.heroId)
        val nativeStage = target.nativeSocial?.playerRelationship?.stage?.stage
        if (nativeSpecial == SpecialRelationType.BELOVED ||
            nativeSpecial == SpecialRelationType.LOVER ||
            nativeStage?.path == RelationPath.ROMANCE
        ) {
            return true
        }
        return (playerRel?.metrics?.total ?: 0) >= BondRules.CONFESSION_MIN_POINTS
    }

}
