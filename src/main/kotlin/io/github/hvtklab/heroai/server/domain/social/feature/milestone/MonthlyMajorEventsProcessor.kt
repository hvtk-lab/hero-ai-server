package io.github.hvtklab.heroai.server.domain.social.feature.milestone

import io.github.hvtklab.heroai.contract.bridge.command.NotificationImportance
import io.github.hvtklab.heroai.contract.bridge.command.PromptPlayerChoiceCommand
import io.github.hvtklab.heroai.contract.bridge.command.ServerCommand
import io.github.hvtklab.heroai.contract.bridge.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.bridge.command.ShowNotificationCommand
import io.github.hvtklab.heroai.contract.bridge.event.DayTickEvent
import io.github.hvtklab.heroai.contract.bridge.event.HeroSnapshot
import io.github.hvtklab.heroai.contract.common.HeroGender
import io.github.hvtklab.heroai.contract.common.HeroPair
import io.github.hvtklab.heroai.contract.common.HeroRelationType
import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.i18n.TextParam
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.social.compatibility.CompatibilityCalculator
import io.github.hvtklab.heroai.server.domain.social.compatibility.PairCompatibility
import io.github.hvtklab.heroai.server.domain.social.model.JournalMessages
import io.github.hvtklab.heroai.server.domain.social.model.MajorEventMemory
import io.github.hvtklab.heroai.server.domain.social.model.MonthlyMajorEventsResult
import io.github.hvtklab.heroai.server.domain.social.model.PendingChoiceContext
import io.github.hvtklab.heroai.server.domain.social.model.ProposalKind
import io.github.hvtklab.heroai.server.domain.social.model.Relationship
import io.github.hvtklab.heroai.server.domain.social.model.RivalContestEvaluation
import io.github.hvtklab.heroai.server.domain.social.model.RivalContestMode
import io.github.hvtklab.heroai.server.domain.social.seeding.nativePlayerBonds
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
class MonthlyMajorEventsProcessor(
    private val random: Random = Random.Default,
    private val maxSwornSiblings: Int = DEFAULT_MAX_SWORN_SIBLINGS,
    private val nextCommandId: () -> CommandId = { CommandId("cmd-${Uuid.generateV7()}") },
    private val settings: SocialSettings? = null,
) {
    internal fun withSettings(snapshot: SocialSettings) =
        MonthlyMajorEventsProcessor(random, maxSwornSiblings, nextCommandId, snapshot)

    /**
     * Evaluates monthly major relationship milestones (Sworn Brotherhood, Confession, Marriage,
     * and Love Rival / Shared Crush prompts) across eligible pairs in [event].
     *
     * Complexity: Time `O(H + R log R + C * H)`, Space `O(H + R)` where `H = event.heroes.size`,
     * `R = existingRelationships.size`, and `C <= R` is the number of candidate pairs >= 600 points.
     */
    fun process(
        event: DayTickEvent,
        existingRelationships: Map<HeroPair, Relationship>,
        playerHeroId: HeroId?,
        activePendingChoices: List<PendingChoiceContext> = emptyList(),
        playerBondsSynced: Boolean = false,
    ): MonthlyMajorEventsResult {
        val heroById = event.heroes.associateBy { it.heroId }
        val working = existingRelationships.toMutableMap()
        val modifiedPairs = linkedSetOf<HeroPair>()
        val commands = mutableListOf<ServerCommand>()
        val pendingChoices = mutableListOf<PendingChoiceContext>()
        val memories = mutableListOf<MajorEventMemory>()
        val gameDay = event.date.gameDay
        val currentMonthIndex = event.date.inWholeMonths
        val playerHero = playerHeroId?.let { heroById[it] }

        if (playerHeroId != null && !playerBondsSynced) {
            for (bond in nativePlayerBonds(event.heroes, playerHeroId, working)) {
                working[bond.pair] = bond
                modifiedPairs += bond.pair
            }
        }

        val pendingProposalNpcs = activePendingChoices
            .filterIsInstance<PendingChoiceContext.Proposal>()
            .mapTo(hashSetOf()) { it.npcId }
        val pendingRivalPairs = activePendingChoices
            .filterIsInstance<PendingChoiceContext.LoveRival>()
            .mapTo(hashSetOf()) { it.suitorId to it.crushId }

        val candidates = working.values
            .filter { rel ->
                rel.metrics.total >= MIN_CANDIDATE_POINTS &&
                    rel.cooldownUntilMonthIndex <= currentMonthIndex &&
                    MilestoneEligibility.isMajorEventEligibleStage(rel.type)
            }
            .shuffled(random)

        for (candidate in candidates) {
            val current = working[candidate.pair] ?: continue
            val heroA = heroById[current.pair.heroA] ?: continue
            val heroB = heroById[current.pair.heroB] ?: continue

            if (MilestoneEligibility.areBloodRelatives(heroA, heroB, current.type)) continue
            if (MilestoneEligibility.areAlreadyNativeSwornOrSpouse(heroA, heroB, playerHeroId)) continue

            val totalCompat = PairCompatibility(
                base = CompatibilityCalculator.evaluate(heroA, heroB),
                dynamic = current.compatibility,
            ).total

            if (tryEvaluateRomanceOrMarriage(
                    relationship = current,
                    heroA = heroA,
                    heroB = heroB,
                    totalCompat = totalCompat,
                    gameDay = gameDay,
                    currentMonthIndex = currentMonthIndex,
                    playerHeroId = playerHeroId,
                    playerHero = playerHero,
                    heroes = event.heroes,
                    working = working,
                    modifiedPairs = modifiedPairs,
                    commands = commands,
                    pendingChoices = pendingChoices,
                    memories = memories,
                    pendingProposalNpcs = pendingProposalNpcs,
                    pendingRivalPairs = pendingRivalPairs,
                )
            ) {
                continue
            }

            val refreshed = working[candidate.pair] ?: continue
            if (refreshed.cooldownUntilMonthIndex > currentMonthIndex) continue

            tryEvaluateSwornBrotherhood(
                relationship = refreshed,
                heroA = heroA,
                heroB = heroB,
                totalCompat = totalCompat,
                gameDay = gameDay,
                currentMonthIndex = currentMonthIndex,
                playerHeroId = playerHeroId,
                working = working,
                modifiedPairs = modifiedPairs,
                commands = commands,
                pendingChoices = pendingChoices,
                memories = memories,
                pendingProposalNpcs = pendingProposalNpcs,
            )
        }

        return MonthlyMajorEventsResult(
            updatedRelationships = modifiedPairs.mapNotNull { working[it] },
            commands = commands,
            pendingChoices = pendingChoices,
            memories = memories,
        )
    }

    private fun tryEvaluateRomanceOrMarriage(
        relationship: Relationship,
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        totalCompat: Int,
        gameDay: Int,
        currentMonthIndex: Int,
        playerHeroId: HeroId?,
        playerHero: HeroSnapshot?,
        heroes: List<HeroSnapshot>,
        working: MutableMap<HeroPair, Relationship>,
        modifiedPairs: MutableSet<HeroPair>,
        commands: MutableList<ServerCommand>,
        pendingChoices: MutableList<PendingChoiceContext>,
        memories: MutableList<MajorEventMemory>,
        pendingProposalNpcs: MutableSet<HeroId>,
        pendingRivalPairs: MutableSet<Pair<HeroId, HeroId>>,
    ): Boolean {
        if (heroA.gender == HeroGender.UNKNOWN ||
            heroB.gender == HeroGender.UNKNOWN ||
            heroA.gender == heroB.gender
        ) {
            return false
        }

        if ((heroA.age != null && heroA.age!! < MIN_ROMANCE_AGE) ||
            (heroB.age != null && heroB.age!! < MIN_ROMANCE_AGE)
        ) {
            return false
        }
        val maxAgeGap = settings?.maxRomanceAgeGap ?: MAX_ROMANCE_AGE_GAP
        if (heroA.age != null && heroB.age != null && abs(heroA.age!! - heroB.age!!) > maxAgeGap) {
            return false
        }

        val playerPartner = MilestoneEligibility.getPlayerNpcPartner(heroA, heroB, playerHeroId)
        val involvesPlayer = playerPartner != null
        val effPts = MilestoneEligibility.effectivePoints(relationship, heroA, heroB, playerHeroId)

        if (!MilestoneEligibility.partnersAvailable(heroA, heroB, playerHeroId, working)) return false

        val isMarriageStep = relationship.type == HeroRelationType.LOVER ||
            (effPts >= MARRIAGE_MIN_POINTS && totalCompat >= MARRIAGE_MIN_COMPAT)
        if (isMarriageStep) {
            if (effPts < MARRIAGE_MIN_POINTS || totalCompat < MARRIAGE_MIN_COMPAT) return false
        } else {
            if (effPts < CONFESSION_MIN_POINTS || totalCompat < CONFESSION_MIN_COMPAT) return false
        }

        val suitor = if (heroA.gender == HeroGender.MALE) heroA else heroB
        val target = if (heroA.gender == HeroGender.MALE) heroB else heroA
        val charmRatio = (maxOf(20, suitor.stats.charm).toDouble() / maxOf(20, target.stats.charm))
            .coerceIn(0.5, 2.0)

        val prob = if (isMarriageStep) {
            100.0 * (effPts + totalCompat * 10.0 - 1300.0) / 300.0 * charmRatio
        } else {
            100.0 * (effPts + totalCompat * 8.0 - 900.0) / 500.0 * charmRatio
        }
        val chance = prob.roundToInt().coerceIn(0, 100)
        if (chance <= 0) return false

        val rivalAndCrush = when {
            !involvesPlayer && playerHero != null && isPlayerSharedCrush(target, playerHero, working) ->
                suitor to target

            !involvesPlayer && playerHero != null && isPlayerSharedCrush(suitor, playerHero, working) ->
                target to suitor

            else -> null
        }

        if (rivalAndCrush != null) {
            val (rival, crush) = rivalAndCrush
            val rivalKey = rival.heroId to crush.heroId
            if (rivalKey !in pendingRivalPairs) {
                val contest = evaluateRivalContest(playerHero!!, rival, heroes, working)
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
                    pairPoints = relationship.metrics.total,
                    totalCompat = totalCompat,
                    contestMode = contest.mode,
                    contestModeLabel = contest.modeLabel,
                    playerContestScore = contest.playerContestScore,
                    suitorContestScore = contest.suitorContestScore,
                    playerBaseCompat = playerBaseCompat,
                    playerCrushFavor = playerCrushFavor,
                )
                pendingRivalPairs += rivalKey
                working[relationship.pair] = relationship.copy(
                    cooldownUntilMonthIndex = currentMonthIndex + REJECTION_COOLDOWN_MONTHS,
                )
                modifiedPairs += relationship.pair
                return true
            }
            return false
        }

        if (random.nextInt(100) >= chance) {
            working[relationship.pair] = relationship.copy(
                cooldownUntilMonthIndex = currentMonthIndex + REJECTION_COOLDOWN_MONTHS,
            )
            modifiedPairs += relationship.pair
            return false
        }

        if (involvesPlayer) {
            if (playerPartner.heroId in pendingProposalNpcs) return false
            val kind = if (isMarriageStep) ProposalKind.MARRY else ProposalKind.CONFESS
            val cmdId = nextCommandId()
            val cityId = playerPartner.cityId
            commands += PromptPlayerChoiceCommand(
                commandId = cmdId,
                title = LocalizedText(
                    templateKey = if (isMarriageStep) "social.proposal.marry.title" else "social.proposal.confess.title",
                    params = mapOf("hero" to HeroParam(playerPartner.heroId, playerPartner.name)),
                    fallbackText = if (isMarriageStep) "Marriage Proposal from ${playerPartner.name}" else "Confession from ${playerPartner.name}",
                ),
                description = LocalizedText(
                    templateKey = if (isMarriageStep) "social.proposal.marry.body" else "social.proposal.confess.body",
                    params = mapOf("hero" to HeroParam(playerPartner.heroId, playerPartner.name)),
                    fallbackText = "${playerPartner.name} wishes to ${if (isMarriageStep) "marry you" else "become lovers"}.",
                ),
                choices = listOf(
                    LocalizedText("social.proposal.accept", fallbackText = "Accept"),
                    LocalizedText("social.proposal.decline", fallbackText = "Decline"),
                ),
            )
            pendingChoices += PendingChoiceContext.Proposal(
                commandId = cmdId,
                kind = kind,
                npcId = playerPartner.heroId,
                npcName = playerPartner.name,
                cityId = cityId,
                cityName = cityId?.value ?: "",
                effectivePoints = effPts,
                totalCompat = totalCompat,
            )
            pendingProposalNpcs += playerPartner.heroId
            working[relationship.pair] = relationship.copy(
                cooldownUntilMonthIndex = currentMonthIndex + PLAYER_PROPOSAL_COOLDOWN_MONTHS,
            )
            modifiedPairs += relationship.pair
            return true
        }

        val completed = completeNpcRomance(relationship, suitor, target, isMarriageStep, gameDay, commands, memories)
        working[relationship.pair] = completed
        modifiedPairs += relationship.pair
        return true
    }

    private fun tryEvaluateSwornBrotherhood(
        relationship: Relationship,
        heroA: HeroSnapshot,
        heroB: HeroSnapshot,
        totalCompat: Int,
        gameDay: Int,
        currentMonthIndex: Int,
        playerHeroId: HeroId?,
        working: MutableMap<HeroPair, Relationship>,
        modifiedPairs: MutableSet<HeroPair>,
        commands: MutableList<ServerCommand>,
        pendingChoices: MutableList<PendingChoiceContext>,
        memories: MutableList<MajorEventMemory>,
        pendingProposalNpcs: MutableSet<HeroId>,
    ): Boolean {
        val effPts = MilestoneEligibility.effectivePoints(relationship, heroA, heroB, playerHeroId)
        if (effPts < SWORN_MIN_POINTS) return false
        if (relationship.type == HeroRelationType.LOVER) return false
        if (totalCompat < SWORN_MIN_COMPAT) return false

        if ((heroA.age != null && heroA.age!! < MIN_SWORN_AGE) ||
            (heroB.age != null && heroB.age!! < MIN_SWORN_AGE)
        ) {
            return false
        }

        val playerPartner = MilestoneEligibility.getPlayerNpcPartner(heroA, heroB, playerHeroId)
        val involvesPlayer = playerPartner != null
        val maxSworn = (settings?.maxSwornSiblings ?: maxSwornSiblings)
            .coerceIn(SocialSettings.MIN_SWORN_SIBLINGS, SocialSettings.MAX_SWORN_SIBLINGS)

        if (!MilestoneEligibility.hasSwornSlot(heroA, working, playerHeroId, maxSworn) ||
            !MilestoneEligibility.hasSwornSlot(heroB, working, playerHeroId, maxSworn)
        ) {
            return false
        }

        val prob = 100.0 * (effPts + totalCompat * 6.0 - 1000.0) / 300.0
        val chance = prob.roundToInt().coerceIn(0, 100)
        if (chance <= 0) return false

        if (random.nextInt(100) >= chance) {
            working[relationship.pair] = relationship.copy(
                cooldownUntilMonthIndex = currentMonthIndex + REJECTION_COOLDOWN_MONTHS,
            )
            modifiedPairs += relationship.pair
            return false
        }

        if (involvesPlayer) {
            if (playerPartner.heroId in pendingProposalNpcs) return false
            val cmdId = nextCommandId()
            val cityId = playerPartner.cityId
            commands += PromptPlayerChoiceCommand(
                commandId = cmdId,
                title = LocalizedText(
                    templateKey = "social.proposal.sworn.title",
                    params = mapOf("hero" to HeroParam(playerPartner.heroId, playerPartner.name)),
                    fallbackText = "Sworn Brotherhood with ${playerPartner.name}",
                ),
                description = LocalizedText(
                    templateKey = "social.proposal.sworn.body",
                    params = mapOf("hero" to HeroParam(playerPartner.heroId, playerPartner.name)),
                    fallbackText = "${playerPartner.name} proposes becoming sworn siblings.",
                ),
                choices = listOf(
                    LocalizedText("social.proposal.accept", fallbackText = "Accept"),
                    LocalizedText("social.proposal.decline", fallbackText = "Decline"),
                ),
            )
            pendingChoices += PendingChoiceContext.Proposal(
                commandId = cmdId,
                kind = ProposalKind.SWORN,
                npcId = playerPartner.heroId,
                npcName = playerPartner.name,
                cityId = cityId,
                cityName = cityId?.value ?: "",
                effectivePoints = effPts,
                totalCompat = totalCompat,
            )
            pendingProposalNpcs += playerPartner.heroId
            working[relationship.pair] = relationship.copy(
                cooldownUntilMonthIndex = currentMonthIndex + PLAYER_PROPOSAL_COOLDOWN_MONTHS,
            )
            modifiedPairs += relationship.pair
            return true
        }

        val newMetrics = if (relationship.metrics.total < SWORN_MILESTONE_POINTS) {
            relationship.metrics.copy(
                favor = relationship.metrics.favor + (SWORN_MILESTONE_POINTS - relationship.metrics.total),
            )
        } else {
            relationship.metrics
        }
        val updated = relationship.copy(
            type = HeroRelationType.SWORN_SIBLING,
            metrics = newMetrics,
            lastInteractionDay = gameDay,
        )
        commands += SetRelationCommand(
            commandId = nextCommandId(),
            pair = updated.pair,
            relationType = HeroRelationType.SWORN_SIBLING,
        )
        commands += ShowNotificationCommand(
            commandId = nextCommandId(),
            title = LocalizedText(
                templateKey = "social.sworn.title",
                fallbackText = "Sworn Brotherhood",
            ),
            message = LocalizedText(
                templateKey = "social.sworn.body",
                params = mapOf(
                    "heroA" to HeroParam(heroA.heroId, heroA.name),
                    "heroB" to HeroParam(heroB.heroId, heroB.name),
                ),
                fallbackText = "${heroA.name} and ${heroB.name} became sworn siblings!",
            ),
            importance = NotificationImportance.HIGH,
            subjectHeroId = heroA.heroId,
        )
        memories += MajorEventMemory(
            category = MemoryCategory.MILESTONE,
            content = JournalMessages.sworn(
                first = HeroParam(heroA.heroId, heroA.name),
                second = HeroParam(heroB.heroId, heroB.name),
            ),
            cityId = heroA.cityId ?: heroB.cityId,
            participantIds = listOf(heroA.heroId, heroB.heroId),
        )
        working[relationship.pair] = updated
        modifiedPairs += relationship.pair
        return true
    }

    private fun completeNpcRomance(
        relationship: Relationship,
        suitor: HeroSnapshot,
        target: HeroSnapshot,
        isMarriage: Boolean,
        gameDay: Int,
        commands: MutableList<ServerCommand>,
        memories: MutableList<MajorEventMemory>,
    ): Relationship {
        val nextType = if (isMarriage) HeroRelationType.SPOUSE else HeroRelationType.LOVER
        val updatedMetrics = if (isMarriage) {
            val deficit = SWORN_MILESTONE_POINTS - relationship.metrics.total
            if (deficit > 0) {
                relationship.metrics.copy(favor = relationship.metrics.favor + deficit)
            } else {
                relationship.metrics
            }
        } else {
            relationship.metrics.copy(favor = relationship.metrics.favor + CONFESSION_FAVOR_BONUS)
        }
        val updated = relationship.copy(
            type = nextType,
            metrics = updatedMetrics,
            lastInteractionDay = gameDay,
        )

        commands += SetRelationCommand(
            commandId = nextCommandId(),
            pair = updated.pair,
            relationType = nextType,
        )
        commands += ShowNotificationCommand(
            commandId = nextCommandId(),
            title = LocalizedText(
                templateKey = if (isMarriage) "social.marriage.title" else "social.confession.title",
                fallbackText = if (isMarriage) "Marriage" else "New Lovers",
            ),
            message = LocalizedText(
                templateKey = if (isMarriage) "social.marriage.body" else "social.confession.body",
                params = mapOf(
                    "suitor" to HeroParam(suitor.heroId, suitor.name),
                    "target" to HeroParam(target.heroId, target.name),
                ),
                fallbackText = if (isMarriage) {
                    "${suitor.name} and ${target.name} got married!"
                } else {
                    "${suitor.name} confessed to ${target.name} and they became lovers!"
                },
            ),
            importance = NotificationImportance.HIGH,
            subjectHeroId = target.heroId,
        )
        memories += MajorEventMemory(
            category = MemoryCategory.ROMANCE,
            content = JournalMessages.npcRomance(
                first = HeroParam(suitor.heroId, suitor.name),
                second = HeroParam(target.heroId, target.name),
                isMarriage = isMarriage,
            ),
            cityId = suitor.cityId ?: target.cityId,
            participantIds = listOf(suitor.heroId, target.heroId),
        )
        return updated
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
    ): Boolean {
        if (playerHero.gender == HeroGender.UNKNOWN ||
            target.gender == HeroGender.UNKNOWN ||
            playerHero.gender == target.gender
        ) {
            return false
        }
        if (target.isPlayerCrush) return true
        if (target.nativePlayerMetrics.total >= CONFESSION_MIN_POINTS) return true
        if (target.playerRelation == HeroRelationType.CLOSE_FRIEND ||
            target.playerRelation == HeroRelationType.LOVER
        ) {
            return true
        }
        val pair = HeroPair.of(playerHero.heroId, target.heroId)
        return (relationships[pair]?.metrics?.total ?: 0) >= CONFESSION_MIN_POINTS
    }

    companion object {
        const val MIN_CANDIDATE_POINTS = 600
        const val SWORN_MIN_POINTS = 1000
        const val SWORN_MIN_COMPAT = 16
        const val SWORN_MILESTONE_POINTS = 1100
        const val MARRIAGE_MIN_POINTS = 1000
        const val MARRIAGE_MIN_COMPAT = 20
        const val CONFESSION_MIN_POINTS = 600
        const val CONFESSION_MIN_COMPAT = 14
        const val CONFESSION_FAVOR_BONUS = 80
        const val MIN_SWORN_AGE = 16
        const val MIN_ROMANCE_AGE = 18
        const val MAX_ROMANCE_AGE_GAP = 15
        const val DEFAULT_MAX_SWORN_SIBLINGS = 3
        const val REJECTION_COOLDOWN_MONTHS = 3
        const val PLAYER_PROPOSAL_COOLDOWN_MONTHS = 6
    }
}
