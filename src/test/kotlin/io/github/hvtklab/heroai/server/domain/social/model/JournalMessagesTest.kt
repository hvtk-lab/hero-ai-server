package io.github.hvtklab.heroai.server.domain.social.model

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.common.i18n.HeroParam
import io.github.hvtklab.heroai.contract.common.i18n.TextParam
import io.github.hvtklab.heroai.contract.common.id.CityId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.RelationLevel
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

class JournalMessagesTest {
    private val first = HeroParam(HeroId("first"), "Lỗ Hưng")
    private val second = HeroParam(HeroId("second"), "Lỗ Túc")

    @Test
    fun conflictPreservesWireValuesAndEnglishFallback() {
        val message = JournalMessages.conflict(first, second, -4)
        assertEquals("journal.conflict", message.templateKey)
        assertEquals(mapOf("first" to first, "second" to second, "delta" to TextParam("-4")), message.params)
        assertEquals("Lỗ Hưng and Lỗ Túc disagreed during a social visit (-4).", message.fallbackText)
    }

    @Test
    fun journalTemplatesMatchSocialUiCatalogsWhenBridgeIsCheckedOut() {
        val catalogs = File("../game-bridge/src/Hvtk.Social.UI/Locales")
        assumeTrue(catalogs.isDirectory, "Requires the game-bridge sibling checkout with Social UI catalogs")
        val messages = buildList {
            add(JournalMessages.conflict(first, second, -4))
            add(JournalMessages.conflictFeud(first, second, -15))
            add(JournalMessages.conflictPride(first, second, -20))
            add(JournalMessages.conflictIdeology(first, second, -15))
            add(JournalMessages.asymmetricSnub(first, second, -15))
            add(JournalMessages.harmony(first, second, 24))
            add(JournalMessages.harmonyDrink(first, second, 24))
            add(JournalMessages.harmonySpar(first, second, 24))
            add(JournalMessages.harmonyCouncil(first, second, 24))
            add(JournalMessages.harmonyHobby(first, second, 24))
            add(JournalMessages.harmonyCourting(first, second, 24))
            add(JournalMessages.harmonyKinship(first, second, 24))
            add(JournalMessages.friendshipPromoted(first, second, RelationLevel.GOOD_FRIEND))
            add(JournalMessages.hostilityEscalated(first, second, RelationLevel.GRUDGE, -20))
            add(JournalMessages.reconciliation(first, second, RelationLevel.UNACQUAINTED))
            add(JournalMessages.sworn(first, second))
            add(JournalMessages.sworn(first, second, battleBond = true))
            add(JournalMessages.sworn(first, second, sharedWine = true))
            add(JournalMessages.sworn(first, second, againstOdds = true))
            add(JournalMessages.npcRomance(first, second, isMarriage = true, fromLovers = true))
            add(JournalMessages.npcRomance(first, second, isMarriage = true, againstOdds = true))
            add(JournalMessages.npcRomance(first, second, isMarriage = false, battleBond = true))
            add(JournalMessages.npcRomance(first, second, isMarriage = false, againstOdds = true))
            add(JournalMessages.bondEnded(first, second, BondType.SPOUSE))
            add(JournalMessages.bondEnded(first, second, BondType.SWORN_BOND))
            add(JournalMessages.bondEnded(first, second, BondType.LOVER))
            add(JournalMessages.bless(first, second))
            add(JournalMessages.rivalDeclined(first, second))
            add(JournalMessages.rivalChosen(first, second))
            add(JournalMessages.rivalRejected(first, second))
            add(JournalMessages.battleSummary("The Battle of Yunzhong", CityId("city"), "Yunzhong", first, second))
            add(JournalMessages.battleSummary("The Battle of Jian'an", CityId("city"), "Jian'an", first, null))
            add(JournalMessages.battleSummary("The Battle of Jian'an", CityId("city"), "Jian'an", null, second))
            for (outcome in listOf(true, false)) {
                add(JournalMessages.battle(outcome, 2, CityId("city"), "Sài Tang"))
                add(JournalMessages.npcRomance(first, second, outcome))
                add(JournalMessages.rivalContest(first, second, RivalContestMode.DUEL, "a duel", 4, 2, outcome))
                ProposalKind.entries.forEach { add(JournalMessages.proposal(first, it, outcome)) }
            }
        }
        val expected = messages.associate { it.templateKey to it.params.keys }
        assertEquals(messages.size, expected.size, "Duplicate journal template key")
        val placeholder = Regex("""\{([a-zA-Z]+)}""")
        val files = catalogs.listFiles { file -> file.extension == "json" }.orEmpty()
        assertTrue(files.isNotEmpty(), "No Social UI catalogs found")
        for (file in files) {
            val translations = ContractJson.decodeFromString<Map<String, String>>(file.readText())
            val actual = translations.filterKeys { it.startsWith("journal.") }.mapValues { (_, value) ->
                placeholder.findAll(value).map { it.groupValues[1] }.toSet()
            }
            assertEquals(expected, actual, file.name)
        }
    }

    @Test
    fun bondEndedFromLegacyTokenDecodesRetiredRolesWithoutCrashing() {
        assertEquals("journal.bond_ended.divorce", JournalMessages.bondEndedFromLegacyToken(first, second, "SPOUSE").templateKey)
        assertEquals("journal.bond_ended.severed_oath", JournalMessages.bondEndedFromLegacyToken(first, second, "SWORN_SIBLING").templateKey)
        assertEquals("journal.bond_ended.breakup", JournalMessages.bondEndedFromLegacyToken(first, second, "BELOVED").templateKey)
        assertEquals("journal.bond_ended.breakup", JournalMessages.bondEndedFromLegacyToken(first, second, "FATHER").templateKey)
    }
}
