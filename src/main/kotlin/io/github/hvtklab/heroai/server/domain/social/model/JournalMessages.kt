package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.common.i18n.CityParam
import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedParam
import io.github.hvtklab.heroai.contract.common.i18n.LocalizedText
import io.github.hvtklab.heroai.contract.common.i18n.TextParam
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.social.model.RelationLevel

internal object JournalMessages {
    private enum class Template(val key: String) {
        CONFLICT("conflict"),
        HARMONY("harmony"),
        FRIENDSHIP_PROMOTED("friendship_promoted"),
        HOSTILITY_ESCALATED("hostility_escalated"),
        RECONCILIATION("reconciliation"),
        BATTLE_WON("battle_won"),
        BATTLE_LOST("battle_lost"),
        SWORN("sworn"),
        MARRIAGE("marriage"),
        CONFESSION("confession"),
        ACCEPTED_SWORN("proposal_accepted.sworn"),
        ACCEPTED_MARRY("proposal_accepted.marry"),
        ACCEPTED_CONFESS("proposal_accepted.confess"),
        DECLINED_SWORN("proposal_declined.sworn"),
        DECLINED_MARRY("proposal_declined.marry"),
        DECLINED_CONFESS("proposal_declined.confess"),
        BLESS("bless"),
        RIVAL_WON("rival_won"),
        RIVAL_LOST("rival_lost"),
        RIVAL_DECLINED("rival_declined"),
        RIVAL_CHOSEN("rival_chosen"),
        RIVAL_REJECTED("rival_rejected"),
    }

    fun conflict(first: HeroParam, second: HeroParam, favorDelta: Int) = text(
        Template.CONFLICT, "${first.fallbackName} and ${second.fallbackName} disagreed during a social visit ($favorDelta).",
        "first" to first, "second" to second, "delta" to TextParam(favorDelta.toString()),
    )

    fun harmony(first: HeroParam, second: HeroParam, favorDelta: Int) = text(
        Template.HARMONY, "${first.fallbackName} and ${second.fallbackName} socialized harmoniously (+$favorDelta).",
        "first" to first, "second" to second, "delta" to TextParam(favorDelta.toString()),
    )

    fun friendshipPromoted(actor: HeroParam, target: HeroParam, level: RelationLevel) = text(
        Template.FRIENDSHIP_PROMOTED,
        "${actor.fallbackName} came to regard ${target.fallbackName} as a ${formatLevelLabel(level)}.",
        "actor" to actor,
        "target" to target,
    )

    fun hostilityEscalated(actor: HeroParam, target: HeroParam, level: RelationLevel, favorDelta: Int) = text(
        Template.HOSTILITY_ESCALATED,
        "After a heated disagreement ($favorDelta), ${actor.fallbackName}'s resentment toward ${target.fallbackName} deepened to ${formatLevelLabel(level)}.",
        "actor" to actor,
        "target" to target,
        "delta" to TextParam(favorDelta.toString()),
    )

    fun reconciliation(actor: HeroParam, target: HeroParam, level: RelationLevel) = text(
        Template.RECONCILIATION,
        "${actor.fallbackName} eased past grievances with ${target.fallbackName} (${formatLevelLabel(level)}).",
        "actor" to actor,
        "target" to target,
    )

    fun battle(won: Boolean, heroCount: Int, cityId: CityId?, cityName: String): LocalizedText {
        val outcome = if (won) "won" else "endured defeat"
        return text(
            if (won) Template.BATTLE_WON else Template.BATTLE_LOST,
            "$heroCount heroes fought together and $outcome at $cityName.",
            "count" to TextParam(heroCount.toString()),
            "city" to (cityId?.let { CityParam(it, cityName) } ?: TextParam(cityName)),
        )
    }

    fun sworn(first: HeroParam, second: HeroParam) = text(
        Template.SWORN, "${first.fallbackName} and ${second.fallbackName} swore an oath of brotherhood.",
        "first" to first, "second" to second,
    )

    fun npcRomance(first: HeroParam, second: HeroParam, isMarriage: Boolean) = text(
        if (isMarriage) Template.MARRIAGE else Template.CONFESSION,
        if (isMarriage) "${first.fallbackName} and ${second.fallbackName} were married."
        else "${first.fallbackName} confessed to ${second.fallbackName} and they became lovers.",
        "first" to first, "second" to second,
    )

    fun proposal(hero: HeroParam, kind: ProposalKind, accepted: Boolean): LocalizedText {
        val template = when (kind) {
            ProposalKind.SWORN -> if (accepted) Template.ACCEPTED_SWORN else Template.DECLINED_SWORN
            ProposalKind.MARRY -> if (accepted) Template.ACCEPTED_MARRY else Template.DECLINED_MARRY
            ProposalKind.CONFESS -> if (accepted) Template.ACCEPTED_CONFESS else Template.DECLINED_CONFESS
        }
        val kindLabel = kind.name.lowercase()
        val fallback = if (accepted) "Accepted ${hero.fallbackName}'s $kindLabel proposal."
        else "${hero.fallbackName} proposed ($kindLabel) but was politely declined."
        return text(template, fallback, "hero" to hero)
    }

    fun bless(suitor: HeroParam, crush: HeroParam) = text(
        Template.BLESS, "Blessed ${suitor.fallbackName} and ${crush.fallbackName}'s romance.",
        "suitor" to suitor, "crush" to crush,
    )

    fun rivalContest(
        suitor: HeroParam,
        crush: HeroParam,
        mode: RivalContestMode,
        modeLabel: String,
        playerScore: Int,
        rivalScore: Int,
        playerWon: Boolean,
    ) = text(
        if (playerWon) Template.RIVAL_WON else Template.RIVAL_LOST,
        if (playerWon) "Defeated ${suitor.fallbackName} in $modeLabel ($playerScore vs $rivalScore) for ${crush.fallbackName}."
        else "${suitor.fallbackName} won $modeLabel ($rivalScore vs $playerScore) and won ${crush.fallbackName}'s heart.",
        "suitor" to suitor, "crush" to crush, "mode" to TextParam(mode.name.lowercase()),
        "playerScore" to TextParam(playerScore.toString()), "rivalScore" to TextParam(rivalScore.toString()),
    )

    fun rivalDeclined(suitor: HeroParam, crush: HeroParam) = text(
        Template.RIVAL_DECLINED, "${crush.fallbackName} turned down ${suitor.fallbackName} in favor of you.",
        "suitor" to suitor, "crush" to crush,
    )

    fun rivalChosen(suitor: HeroParam, crush: HeroParam) = text(
        Template.RIVAL_CHOSEN, "${crush.fallbackName} chose ${suitor.fallbackName}.",
        "suitor" to suitor, "crush" to crush,
    )

    fun rivalRejected(suitor: HeroParam, crush: HeroParam) = text(
        Template.RIVAL_REJECTED, "You rejected ${suitor.fallbackName}'s pursuit of ${crush.fallbackName}.",
        "suitor" to suitor, "crush" to crush,
    )

    private fun formatLevelLabel(level: RelationLevel): String =
        level.name.lowercase().split('_').joinToString(" ") { word ->
            word.replaceFirstChar { it.uppercaseChar() }
        }

    private fun text(template: Template, fallback: String, vararg params: Pair<String, LocalizedParam>) =
        LocalizedText("journal.${template.key}", params.toMap(), fallback)
}
