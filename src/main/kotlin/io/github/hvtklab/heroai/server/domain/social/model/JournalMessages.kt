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
        CONFLICT_FEUD("conflict.feud_clash"),
        CONFLICT_PRIDE("conflict.pride"),
        CONFLICT_IDEOLOGY("conflict.ideology"),
        ASYMMETRIC_SNUB("asymmetric_snub"),
        HARMONY("harmony"),
        HARMONY_DRINK("harmony.drink"),
        HARMONY_SPAR("harmony.spar"),
        HARMONY_COUNCIL("harmony.council"),
        HARMONY_HOBBY("harmony.hobby"),
        HARMONY_COURTING("harmony.courting"),
        HARMONY_KINSHIP("harmony.kinship"),
        FRIENDSHIP_PROMOTED("friendship_promoted"),
        HOSTILITY_ESCALATED("hostility_escalated"),
        RECONCILIATION("reconciliation"),
        BATTLE_WON("battle_won"),
        BATTLE_LOST("battle_lost"),
        BATTLE_SUMMARY("battle_summary"),
        BATTLE_SUMMARY_VS_BANDITS("battle_summary.vs_bandits"),
        BATTLE_SUMMARY_LOST_TO_BANDITS("battle_summary.lost_to_bandits"),
        SWORN("sworn"),
        SWORN_BATTLE_BOND("sworn.battle_bond"),
        SWORN_WINE("sworn.wine"),
        SWORN_AGAINST_ODDS("sworn.against_odds"),
        MARRIAGE("marriage"),
        MARRIAGE_FROM_LOVERS("marriage.from_lovers"),
        MARRIAGE_AGAINST_ODDS("marriage.against_odds"),
        CONFESSION("confession"),
        CONFESSION_BATTLE_BOND("confession.battle_bond"),
        CONFESSION_AGAINST_ODDS("confession.against_odds"),
        BOND_ENDED_DIVORCE("bond_ended.divorce"),
        BOND_ENDED_SEVERED_OATH("bond_ended.severed_oath"),
        BOND_ENDED_BREAKUP("bond_ended.breakup"),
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

    fun conflictFeud(first: HeroParam, second: HeroParam, favorDelta: Int) = text(
        Template.CONFLICT_FEUD,
        "${first.fallbackName} and ${second.fallbackName} crossed paths and clashed over old grievances ($favorDelta).",
        "first" to first, "second" to second, "delta" to TextParam(favorDelta.toString()),
    )

    fun conflictPride(first: HeroParam, second: HeroParam, favorDelta: Int) = text(
        Template.CONFLICT_PRIDE,
        "${first.fallbackName} and ${second.fallbackName} clashed in a battle of pride, neither willing to yield ($favorDelta).",
        "first" to first, "second" to second, "delta" to TextParam(favorDelta.toString()),
    )

    fun conflictIdeology(first: HeroParam, second: HeroParam, favorDelta: Int) = text(
        Template.CONFLICT_IDEOLOGY,
        "${first.fallbackName} and ${second.fallbackName} argued sharply over differing convictions ($favorDelta).",
        "first" to first, "second" to second, "delta" to TextParam(favorDelta.toString()),
    )

    fun asymmetricSnub(actor: HeroParam, target: HeroParam, favorDelta: Int) = text(
        Template.ASYMMETRIC_SNUB,
        "${actor.fallbackName} sought out ${target.fallbackName} in goodwill, but was met with cold resentment ($favorDelta).",
        "actor" to actor, "target" to target, "delta" to TextParam(favorDelta.toString()),
    )

    fun harmony(first: HeroParam, second: HeroParam, favorDelta: Int) = text(
        Template.HARMONY, "${first.fallbackName} and ${second.fallbackName} socialized harmoniously (+$favorDelta).",
        "first" to first, "second" to second, "delta" to TextParam(favorDelta.toString()),
    )

    fun harmonyDrink(first: HeroParam, second: HeroParam, favorDelta: Int) = text(
        Template.HARMONY_DRINK,
        "${first.fallbackName} and ${second.fallbackName} shared wine and spoke warmly late into the evening (+$favorDelta).",
        "first" to first, "second" to second, "delta" to TextParam(favorDelta.toString()),
    )

    fun harmonySpar(first: HeroParam, second: HeroParam, favorDelta: Int) = text(
        Template.HARMONY_SPAR,
        "${first.fallbackName} and ${second.fallbackName} sparred and traded martial insights (+$favorDelta).",
        "first" to first, "second" to second, "delta" to TextParam(favorDelta.toString()),
    )

    fun harmonyCouncil(first: HeroParam, second: HeroParam, favorDelta: Int) = text(
        Template.HARMONY_COUNCIL,
        "${first.fallbackName} and ${second.fallbackName} discussed strategy and statecraft in earnest (+$favorDelta).",
        "first" to first, "second" to second, "delta" to TextParam(favorDelta.toString()),
    )

    fun harmonyHobby(first: HeroParam, second: HeroParam, favorDelta: Int) = text(
        Template.HARMONY_HOBBY,
        "${first.fallbackName} and ${second.fallbackName} bonded over shared pursuits (+$favorDelta).",
        "first" to first, "second" to second, "delta" to TextParam(favorDelta.toString()),
    )

    fun harmonyCourting(first: HeroParam, second: HeroParam, favorDelta: Int) = text(
        Template.HARMONY_COURTING,
        "${first.fallbackName} and ${second.fallbackName} spent a quiet, affectionate time together (+$favorDelta).",
        "first" to first, "second" to second, "delta" to TextParam(favorDelta.toString()),
    )

    fun harmonyKinship(first: HeroParam, second: HeroParam, favorDelta: Int) = text(
        Template.HARMONY_KINSHIP,
        "${first.fallbackName} and ${second.fallbackName} gathered to strengthen their bond (+$favorDelta).",
        "first" to first, "second" to second, "delta" to TextParam(favorDelta.toString()),
    )

    fun friendshipPromoted(actor: HeroParam, target: HeroParam, level: RelationLevel) = text(
        Template.FRIENDSHIP_PROMOTED,
        "${actor.fallbackName} came to regard ${target.fallbackName} as ${formatLevelLabel(level)}.",
        "actor" to actor,
        "target" to target,
        "level" to TextParam(level.tier.toString()),
    )

    fun hostilityEscalated(actor: HeroParam, target: HeroParam, level: RelationLevel, favorDelta: Int) = text(
        Template.HOSTILITY_ESCALATED,
        "After a heated disagreement ($favorDelta), ${actor.fallbackName}'s resentment toward ${target.fallbackName} deepened to ${formatLevelLabel(level)}.",
        "actor" to actor,
        "target" to target,
        "delta" to TextParam(favorDelta.toString()),
        "level" to TextParam(level.tier.toString()),
    )

    fun reconciliation(actor: HeroParam, target: HeroParam, level: RelationLevel) = text(
        Template.RECONCILIATION,
        "${actor.fallbackName} eased past grievances with ${target.fallbackName} (${formatLevelLabel(level)}).",
        "actor" to actor,
        "target" to target,
        "level" to TextParam(level.tier.toString()),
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

    fun battleSummary(
        battleName: String?,
        cityId: CityId?,
        cityName: String,
        winnerFaction: HeroParam?,
        loserFaction: HeroParam?,
    ): LocalizedText {
        val displayBattle = battleName?.takeIf { it.isNotBlank() } ?: cityName
        val battleParam: LocalizedParam = if (!battleName.isNullOrBlank()) {
            TextParam(battleName)
        } else if (cityId != null) {
            CityParam(cityId, cityName)
        } else {
            TextParam(cityName)
        }
        return when {
            winnerFaction != null && loserFaction != null -> text(
                Template.BATTLE_SUMMARY,
                "$displayBattle: ${winnerFaction.fallbackName} defeated ${loserFaction.fallbackName}.",
                "battle" to battleParam,
                "winner" to winnerFaction,
                "loser" to loserFaction,
            )
            winnerFaction != null -> text(
                Template.BATTLE_SUMMARY_VS_BANDITS,
                "$displayBattle: ${winnerFaction.fallbackName} defeated bandits.",
                "battle" to battleParam,
                "winner" to winnerFaction,
            )
            loserFaction != null -> text(
                Template.BATTLE_SUMMARY_LOST_TO_BANDITS,
                "$displayBattle: ${loserFaction.fallbackName} was defeated by bandits.",
                "battle" to battleParam,
                "loser" to loserFaction,
            )
            else -> text(
                Template.BATTLE_WON,
                "$displayBattle concluded.",
                "count" to TextParam("0"),
                "city" to battleParam,
            )
        }
    }

    fun sworn(
        first: HeroParam,
        second: HeroParam,
        againstOdds: Boolean = false,
        battleBond: Boolean = false,
        sharedWine: Boolean = false,
    ): LocalizedText {
        val (template, fallback) = when {
            againstOdds -> Template.SWORN_AGAINST_ODDS to
                "Against all expectations, ${first.fallbackName} and ${second.fallbackName} set aside their differences and swore an oath of brotherhood."
            battleBond -> Template.SWORN_BATTLE_BOND to
                "Forged through battles fought side by side, ${first.fallbackName} and ${second.fallbackName} swore an oath of brotherhood."
            sharedWine -> Template.SWORN_WINE to
                "Over cups of fine wine, ${first.fallbackName} and ${second.fallbackName} swore an oath of brotherhood."
            else -> Template.SWORN to
                "${first.fallbackName} and ${second.fallbackName} swore an oath of brotherhood."
        }
        return text(template, fallback, "first" to first, "second" to second)
    }

    fun npcRomance(
        first: HeroParam,
        second: HeroParam,
        isMarriage: Boolean,
        fromLovers: Boolean = false,
        againstOdds: Boolean = false,
        battleBond: Boolean = false,
    ): LocalizedText {
        val (template, fallback) = if (isMarriage) {
            when {
                againstOdds -> Template.MARRIAGE_AGAINST_ODDS to
                    "Against all odds, ${first.fallbackName} won ${second.fallbackName}'s hand in marriage."
                fromLovers -> Template.MARRIAGE_FROM_LOVERS to
                    "${first.fallbackName} and ${second.fallbackName}, long devoted as lovers, finally wed."
                else -> Template.MARRIAGE to
                    "${first.fallbackName} and ${second.fallbackName} pledged their lives in marriage after deep mutual trust."
            }
        } else {
            when {
                againstOdds -> Template.CONFESSION_AGAINST_ODDS to
                    "Against all expectations, ${first.fallbackName} confessed to ${second.fallbackName} and won their heart."
                battleBond -> Template.CONFESSION_BATTLE_BOND to
                    "Moved by battles fought side by side, ${first.fallbackName} confessed to ${second.fallbackName} and they became lovers."
                else -> Template.CONFESSION to
                    "${first.fallbackName} confessed to ${second.fallbackName} and they became lovers."
            }
        }
        return text(template, fallback, "first" to first, "second" to second)
    }

    fun bondEnded(
        first: HeroParam,
        second: HeroParam,
        bond: io.github.hvtklab.heroai.contract.social.model.BondType,
    ): LocalizedText {
        val (template, fallback) = when (bond) {
            io.github.hvtklab.heroai.contract.social.model.BondType.SPOUSE -> Template.BOND_ENDED_DIVORCE to
                "${first.fallbackName} and ${second.fallbackName} dissolved their marriage and parted ways."
            io.github.hvtklab.heroai.contract.social.model.BondType.SWORN_BOND -> Template.BOND_ENDED_SEVERED_OATH to
                "${first.fallbackName} and ${second.fallbackName} broke their sworn oath and severed ties."
            io.github.hvtklab.heroai.contract.social.model.BondType.BELOVED,
            io.github.hvtklab.heroai.contract.social.model.BondType.LOVER,
            -> Template.BOND_ENDED_BREAKUP to
                "${first.fallbackName} and ${second.fallbackName} ended their romance and went their separate ways."
        }
        return text(template, fallback, "first" to first, "second" to second)
    }

    /** Decodes retired `SpecialRelationType` tokens for historical journal display (`#81`, B12). */
    fun bondEndedFromLegacyToken(
        first: HeroParam,
        second: HeroParam,
        rawRoleToken: String,
    ): LocalizedText {
        val bond = LegacySpecialRelationDecoder.decodeBondOrNull(rawRoleToken)
        return if (bond != null) {
            bondEnded(first, second, bond)
        } else {
            text(
                Template.BOND_ENDED_BREAKUP,
                "${first.fallbackName} and ${second.fallbackName} ended their tie and went their separate ways.",
                "first" to first,
                "second" to second,
            )
        }
    }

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
