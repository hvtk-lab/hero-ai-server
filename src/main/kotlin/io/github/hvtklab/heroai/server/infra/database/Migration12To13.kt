package io.github.hvtklab.heroai.server.infra.database

import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.server.domain.social.model.LegacySpecialRelationDecoder
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondEndReason
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondSource
import io.github.hvtklab.heroai.server.domain.social.model.SocialBondStatus
import io.github.hvtklab.heroai.server.domain.social.model.priorityRank
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal val migration12To13 = object : Migration(12, 13) {
    override suspend fun migrate(connection: SQLiteConnection) {
        migrate12To13Internal(connection, beforeSwapHook = null)
    }
}

private data class LegacySpecialRow(
    val id: Long,
    val campaignKey: String,
    val heroA: String,
    val heroB: String,
    val bondType: BondType,
    val status: SocialBondStatus,
    val endReason: SocialBondEndReason?,
    val source: SocialBondSource,
    val startedDay: Int,
    val endedDay: Int?,
    val isReverted: Boolean,
)

private data class MergedEpisode(
    val oldIds: MutableList<Long>,
    val campaignKey: String,
    val heroA: String,
    val heroB: String,
    val bondType: BondType,
    var status: SocialBondStatus,
    var endReason: SocialBondEndReason?,
    val source: SocialBondSource,
    var startedDay: Int,
    var endedDay: Int?,
    val isReverted: Boolean,
)

private data class EpisodeMapRow(
    val oldRowId: Long,
    val campaignKey: String,
    val heroA: String,
    val heroB: String,
    val bondType: BondType,
    val episodeId: Long,
    val startedDay: Int,
    val endedDay: Int?,
)

private data class BranchKey(
    val campaignKey: String,
    val isReverted: Boolean,
    val heroA: String,
    val heroB: String,
)

/**
 * Atomic manual Room `12 → 13` migration (`#81`, Section 5):
 * 1. Creates `bond_evidence_edges`, `bond_evidence_coverage`, `social_bonds`, `relationships_v13`,
 *    and staging table `_v13_sr_episode_map`.
 * 2. Copies explicit non-role columns into `relationships_v13` (no `SELECT *`).
 * 3. Drops legacy blood labels from both `special_relations` and `relationships.special_role`
 *    without fabricating family edges.
 * 4. Merges compatible directed rows per canonical pair/branch into `social_bonds` episodes,
 *    resolving overlapping active rows by priority (`SPOUSE > BELOVED > LOVER > SWORN_BOND`)
 *    without emitting `DIVORCED`.
 * 5. Converts score-only bond labels (latest non-reverted snapshot BEFORE filtering bond labels)
 *    into `LEGACY` / `UNVERIFIED` when no mutable history exists on that branch.
 * 6. Remaps `_kinship.rowIds` in `pending_commands` (pending, reopenable acked, `_refused`) and
 *    persistently invalidates unmappable intents without marking them `APPLIED`.
 * 7. Verifies row counts, active uniqueness, validity, dangling repairs, `PRAGMA foreign_key_check`,
 *    and `PRAGMA integrity_check` before swapping tables; throws on any unsafe condition.
 */
internal suspend fun migrate12To13Internal(
    connection: SQLiteConnection,
    beforeSwapHook: (() -> Unit)? = null,
) {
    connection.execSQL(
        """CREATE TABLE bond_evidence_edges (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            campaign_key TEXT NOT NULL,
            owner_id TEXT NOT NULL,
            target_id TEXT NOT NULL,
            source TEXT NOT NULL,
            slot TEXT NOT NULL,
            bond_type TEXT NOT NULL,
            observed_day INTEGER NOT NULL,
            ended_day INTEGER,
            is_reverted INTEGER NOT NULL DEFAULT 0
        )""",
    )
    connection.execSQL(
        """CREATE TABLE bond_evidence_coverage (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            campaign_key TEXT NOT NULL,
            owner_id TEXT NOT NULL,
            source TEXT NOT NULL,
            slot TEXT NOT NULL,
            status TEXT NOT NULL,
            observed_day INTEGER NOT NULL,
            is_reverted INTEGER NOT NULL DEFAULT 0
        )""",
    )
    connection.execSQL(
        """CREATE TABLE social_bonds (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            campaign_key TEXT NOT NULL,
            hero_a_id TEXT NOT NULL,
            hero_b_id TEXT NOT NULL,
            bond_type TEXT NOT NULL,
            status TEXT NOT NULL,
            source TEXT NOT NULL,
            started_day INTEGER NOT NULL,
            ended_day INTEGER,
            end_reason TEXT,
            native_confirmed_game_day INTEGER,
            is_reverted INTEGER NOT NULL DEFAULT 0
        )""",
    )
    connection.execSQL(
        """CREATE TABLE relationships_v13 (
            campaign_key TEXT NOT NULL,
            hero_a_id TEXT NOT NULL,
            hero_b_id TEXT NOT NULL,
            game_day INTEGER NOT NULL,
            favor INTEGER NOT NULL,
            respect INTEGER NOT NULL,
            gratitude INTEGER NOT NULL,
            approval INTEGER NOT NULL,
            favor_b_to_a INTEGER NOT NULL DEFAULT 0,
            respect_b_to_a INTEGER NOT NULL DEFAULT 0,
            gratitude_b_to_a INTEGER NOT NULL DEFAULT 0,
            approval_b_to_a INTEGER NOT NULL DEFAULT 0,
            battle_compat INTEGER NOT NULL,
            social_compat INTEGER NOT NULL,
            stage_a_to_b TEXT NOT NULL DEFAULT 'NONE',
            stage_b_to_a TEXT NOT NULL DEFAULT 'NONE',
            last_interaction_day INTEGER NOT NULL,
            cooldown_until_month_index INTEGER NOT NULL,
            is_reverted INTEGER NOT NULL,
            PRIMARY KEY(campaign_key, hero_a_id, hero_b_id, game_day)
        )""",
    )
    connection.execSQL(
        """CREATE TABLE _v13_sr_episode_map (
            old_row_id INTEGER NOT NULL,
            campaign_key TEXT NOT NULL,
            hero_a_id TEXT NOT NULL,
            hero_b_id TEXT NOT NULL,
            bond_type TEXT NOT NULL,
            episode_id INTEGER NOT NULL,
            started_day INTEGER NOT NULL,
            ended_day INTEGER,
            PRIMARY KEY(old_row_id, episode_id)
        )""",
    )

    // Step 2: Explicit column copy into relationships_v13 (drops special_role).
    connection.execSQL(
        """INSERT INTO relationships_v13 (
            campaign_key, hero_a_id, hero_b_id, game_day,
            favor, respect, gratitude, approval,
            favor_b_to_a, respect_b_to_a, gratitude_b_to_a, approval_b_to_a,
            battle_compat, social_compat,
            stage_a_to_b, stage_b_to_a,
            last_interaction_day, cooldown_until_month_index, is_reverted
        )
        SELECT
            campaign_key, hero_a_id, hero_b_id, game_day,
            favor, respect, gratitude, approval,
            favor_b_to_a, respect_b_to_a, gratitude_b_to_a, approval_b_to_a,
            battle_compat, social_compat,
            stage_a_to_b, stage_b_to_a,
            last_interaction_day, cooldown_until_month_index, is_reverted
        FROM relationships""",
    )

    val oldRelCount = queryLong(connection, "SELECT COUNT(*) FROM relationships")
    val newRelCount = queryLong(connection, "SELECT COUNT(*) FROM relationships_v13")
    if (oldRelCount != newRelCount) {
        throw IllegalStateException("Migration 12->13 row count mismatch on relationships: old=$oldRelCount new=$newRelCount")
    }

    // Step 3 & 4: Migrate special_relations (bonds only; drop blood labels).
    val legacyRows = mutableListOf<LegacySpecialRow>()
    connection.prepare(
        """SELECT id, campaign_key, owner_id, partner_id, role, status, end_reason, source, started_day, ended_day, is_reverted
           FROM special_relations
           ORDER BY campaign_key ASC,
                    CASE WHEN owner_id <= partner_id THEN owner_id ELSE partner_id END ASC,
                    CASE WHEN owner_id <= partner_id THEN partner_id ELSE owner_id END ASC,
                    started_day ASC, id ASC""",
    ).use { stmt ->
        while (stmt.step()) {
            val id = stmt.getLong(0)
            val campaignKey = stmt.getText(1)
            val ownerId = stmt.getText(2)
            val partnerId = stmt.getText(3)
            val roleRaw = stmt.getText(4)
            if (LegacySpecialRelationDecoder.isBloodToken(roleRaw)) continue
            val bondType = LegacySpecialRelationDecoder.decodeBondOrNull(roleRaw)
                ?: throw IllegalStateException("Migration 12->13 unknown special_relations role='$roleRaw' id=$id")
            if (ownerId == partnerId) {
                throw IllegalStateException("Migration 12->13 self-pair in special_relations id=$id hero=$ownerId")
            }
            val status = SocialBondStatus.valueOf(stmt.getText(5))
            if (status == SocialBondStatus.UNVERIFIED) {
                throw IllegalStateException("Migration 12->13 unexpected UNVERIFIED status in v12 special_relations id=$id")
            }
            val endReason = if (stmt.isNull(6)) null else SocialBondEndReason.valueOf(stmt.getText(6))
            val source = SocialBondSource.valueOf(stmt.getText(7))
            val startedDay = stmt.getLong(8).toInt()
            val endedDay = if (stmt.isNull(9)) null else stmt.getLong(9).toInt()
            val isReverted = stmt.getLong(10) != 0L
            if (status == SocialBondStatus.ENDED && endedDay == null) {
                throw IllegalStateException("Migration 12->13 ENDED row missing ended_day id=$id")
            }
            if (status == SocialBondStatus.ACTIVE && endedDay != null) {
                throw IllegalStateException("Migration 12->13 ACTIVE row has ended_day=$endedDay id=$id")
            }
            if (endedDay != null && endedDay < startedDay) {
                throw IllegalStateException("Migration 12->13 ended_day < started_day id=$id ($endedDay < $startedDay)")
            }
            val (a, b) = if (ownerId <= partnerId) ownerId to partnerId else partnerId to ownerId
            legacyRows += LegacySpecialRow(
                id = id,
                campaignKey = campaignKey,
                heroA = a,
                heroB = b,
                bondType = bondType,
                status = status,
                endReason = endReason,
                source = source,
                startedDay = startedDay,
                endedDay = endedDay,
                isReverted = isReverted,
            )
        }
    }

    val nonRevertedPairsWithHistory = hashSetOf<Triple<String, String, String>>()
    val grouped = legacyRows.groupBy { BranchKey(it.campaignKey, it.isReverted, it.heroA, it.heroB) }
    val episodeMap = mutableMapOf<Pair<String, Long>, MutableList<EpisodeMapRow>>()

    for ((branch, rows) in grouped) {
        if (!branch.isReverted) {
            nonRevertedPairsWithHistory += Triple(branch.campaignKey, branch.heroA, branch.heroB)
        }
        val mergedEpisodes = resolveBranchEpisodes(branch, rows)

        for (ep in mergedEpisodes.sortedWith(compareBy({ it.startedDay }, { it.endedDay ?: Int.MAX_VALUE }, { it.oldIds.minOrNull() ?: 0L }))) {
            val episodeId = insertSocialBond(connection, ep)
            for (oldId in ep.oldIds.distinct()) {
                val mapRow = EpisodeMapRow(
                    oldRowId = oldId,
                    campaignKey = ep.campaignKey,
                    heroA = ep.heroA,
                    heroB = ep.heroB,
                    bondType = ep.bondType,
                    episodeId = episodeId,
                    startedDay = ep.startedDay,
                    endedDay = ep.endedDay,
                )
                episodeMap.getOrPut(ep.campaignKey to oldId) { mutableListOf() }.add(mapRow)
                insertEpisodeMap(connection, mapRow)
            }
        }
    }

    // Step 5: Score-only fallback -> LEGACY / UNVERIFIED using latest non-reverted snapshot BEFORE filtering bond labels.
    data class ScoreFallbackCandidate(
        val campaignKey: String,
        val heroA: String,
        val heroB: String,
        val gameDay: Int,
        val bondType: BondType,
    )

    val fallbackByPair = linkedMapOf<Triple<String, String, String>, ScoreFallbackCandidate>()
    connection.prepare(
        """SELECT r.campaign_key, r.hero_a_id, r.hero_b_id, r.game_day, r.special_role
           FROM relationships r
           INNER JOIN (
               SELECT campaign_key, hero_a_id, hero_b_id, MAX(game_day) AS max_game_day
               FROM relationships
               WHERE is_reverted = 0
               GROUP BY campaign_key, hero_a_id, hero_b_id
           ) latest
             ON r.campaign_key = latest.campaign_key
            AND r.hero_a_id = latest.hero_a_id
            AND r.hero_b_id = latest.hero_b_id
            AND r.game_day = latest.max_game_day
            AND r.is_reverted = 0
           ORDER BY r.campaign_key ASC, r.hero_a_id ASC, r.hero_b_id ASC""",
    ).use { stmt ->
        while (stmt.step()) {
            if (stmt.isNull(4)) continue
            val roleRaw = stmt.getText(4)
            if (LegacySpecialRelationDecoder.isBloodToken(roleRaw)) continue
            val bondType = LegacySpecialRelationDecoder.decodeBondOrNull(roleRaw)
                ?: throw IllegalStateException("Migration 12->13 unknown relationships.special_role='$roleRaw'")
            val campaignKey = stmt.getText(0)
            val rawA = stmt.getText(1)
            val rawB = stmt.getText(2)
            if (rawA == rawB) {
                throw IllegalStateException("Migration 12->13 self-pair in relationships campaign=$campaignKey hero=$rawA")
            }
            val (a, b) = if (rawA <= rawB) rawA to rawB else rawB to rawA
            val pairKey = Triple(campaignKey, a, b)
            if (pairKey in nonRevertedPairsWithHistory) continue
            val gameDay = stmt.getLong(3).toInt()
            val prev = fallbackByPair[pairKey]
            if (prev == null ||
                gameDay > prev.gameDay ||
                (gameDay == prev.gameDay && bondType.priorityRank() > prev.bondType.priorityRank())
            ) {
                fallbackByPair[pairKey] = ScoreFallbackCandidate(campaignKey, a, b, gameDay, bondType)
            }
        }
    }

    for (candidate in fallbackByPair.values) {
        insertSocialBond(
            connection,
            MergedEpisode(
                oldIds = mutableListOf(),
                campaignKey = candidate.campaignKey,
                heroA = candidate.heroA,
                heroB = candidate.heroB,
                bondType = candidate.bondType,
                status = SocialBondStatus.UNVERIFIED,
                endReason = null,
                source = SocialBondSource.LEGACY,
                startedDay = candidate.gameDay,
                endedDay = null,
                isReverted = false,
            ),
        )
    }

    // Step 6: Remap _kinship.rowIds in pending_commands (pending, reopenable acked, and _refused).
    data class CommandUpdate(val id: Long, val payload: String, val invalidate: Boolean)

    val commandUpdates = mutableListOf<CommandUpdate>()
    val verifiedEpisodeIds = mutableListOf<Triple<String, Long, BondType>>()
    connection.prepare(
        "SELECT id, campaign_key, game_day, payload_json FROM pending_commands WHERE payload_json LIKE '%_kinship%'",
    ).use { stmt ->
        while (stmt.step()) {
            val id = stmt.getLong(0)
            val campaignKey = stmt.getText(1)
            val cmdGameDay = stmt.getLong(2).toInt()
            val rawPayload = stmt.getText(3)
            val root = runCatching { ContractJson.parseToJsonElement(rawPayload).jsonObject }.getOrNull()
            val kinship = root?.get("_kinship") as? JsonObject ?: continue
            val pairObj = root["pair"] as? JsonObject
            val pairA = pairObj?.get("heroA")?.jsonPrimitive?.content
            val pairB = pairObj?.get("heroB")?.jsonPrimitive?.content
            val cmdRelation = root["relation"]?.jsonPrimitive?.content?.let(LegacySpecialRelationDecoder::decodeBondOrNull)
            val kinshipRole = kinship["role"]?.jsonPrimitive?.content?.let(LegacySpecialRelationDecoder::decodeBondOrNull)
            val oldIds = kinship["rowIds"]?.let { el ->
                runCatching { el.jsonArray.mapNotNull { it.jsonPrimitive.longOrNull } }.getOrNull()
            }

            if (pairA == null || pairB == null || cmdRelation == null || kinshipRole == null ||
                cmdRelation != kinshipRole || oldIds.isNullOrEmpty()
            ) {
                commandUpdates += CommandUpdate(id, markInvalidatedPayload(root, "malformed_kinship_intent"), invalidate = true)
                continue
            }
            val (canonA, canonB) = if (pairA <= pairB) pairA to pairB else pairB to pairA
            val matchedPerOldId = oldIds.map { oldId ->
                episodeMap[campaignKey to oldId].orEmpty().filter { ep ->
                    ep.campaignKey == campaignKey &&
                        ep.heroA == canonA &&
                        ep.heroB == canonB &&
                        ep.bondType == cmdRelation &&
                        ep.startedDay <= cmdGameDay &&
                        (ep.endedDay == null || ep.endedDay > cmdGameDay)
                }
            }
            if (matchedPerOldId.any { it.size != 1 }) {
                commandUpdates += CommandUpdate(id, markInvalidatedPayload(root, "ambiguous_or_mismatched_episode"), invalidate = true)
                continue
            }
            val validRows = matchedPerOldId.map { it.single() }
            val distinctEpisodeIds = validRows.map { it.episodeId }.distinct()
            if (distinctEpisodeIds.size != 1) {
                commandUpdates += CommandUpdate(id, markInvalidatedPayload(root, "ambiguous_or_mismatched_episode"), invalidate = true)
                continue
            }
            val episodeId = distinctEpisodeIds.single()
            val expectedBond = kinship["expectedRole"]?.jsonPrimitive?.content
                ?.takeUnless { LegacySpecialRelationDecoder.isBloodToken(it) }
                ?.let(LegacySpecialRelationDecoder::decodeBondOrNull)
            val rewrittenKinship = buildJsonObject {
                put("bond", cmdRelation.name)
                put("episodeIds", JsonArray(listOf(JsonPrimitive(episodeId))))
                if (expectedBond != null) put("expectedBond", expectedBond.name)
                kinship["stageA"]?.let { put("stageA", it) }
                kinship["stageB"]?.let { put("stageB", it) }
                kinship["direct"]?.let { put("direct", it) }
                kinship["_refused"]?.let { put("_refused", it) }
            }
            val newRoot = JsonObject(root + ("_kinship" to rewrittenKinship))
            commandUpdates += CommandUpdate(id, newRoot.toString(), invalidate = false)
            verifiedEpisodeIds += Triple(campaignKey, episodeId, cmdRelation)
        }
    }

    for (update in commandUpdates) {
        connection.prepare(
            if (update.invalidate) {
                "UPDATE pending_commands SET is_reverted = 1, acked = 1, applied_game_day = NULL, payload_json = ? WHERE id = ?"
            } else {
                "UPDATE pending_commands SET payload_json = ? WHERE id = ?"
            },
        ).use { stmt ->
            stmt.bindText(1, update.payload)
            stmt.bindLong(2, update.id)
            stmt.step()
        }
    }

    // Optional test hook to verify atomic rollback before swapping tables (M09).
    beforeSwapHook?.invoke()

    // Step 7: Invariant & integrity checks before swapping tables.
    val duplicateActive = queryLong(
        connection,
        """SELECT COUNT(*) FROM (
               SELECT 1 FROM social_bonds
               WHERE is_reverted = 0 AND status = 'ACTIVE'
               GROUP BY campaign_key, hero_a_id, hero_b_id
               HAVING COUNT(*) > 1
           )""",
    )
    if (duplicateActive > 0) {
        throw IllegalStateException("Migration 12->13 invariant failed: $duplicateActive duplicate ACTIVE pair(s)")
    }

    val invalidRows = queryLong(
        connection,
        """SELECT COUNT(*) FROM social_bonds
           WHERE hero_a_id = hero_b_id
              OR bond_type NOT IN ('SWORN_BOND', 'BELOVED', 'LOVER', 'SPOUSE')
              OR (status = 'ENDED' AND ended_day IS NULL)
              OR (status IN ('ACTIVE', 'UNVERIFIED') AND ended_day IS NOT NULL)
              OR ended_day < started_day""",
    )
    if (invalidRows > 0) {
        throw IllegalStateException("Migration 12->13 invariant failed: $invalidRows invalid social_bonds row(s)")
    }

    for ((campaignKey, episodeId, bondType) in verifiedEpisodeIds) {
        val found = connection.prepare(
            "SELECT COUNT(*) FROM social_bonds WHERE id = ? AND campaign_key = ? AND bond_type = ?",
        ).use { stmt ->
            stmt.bindLong(1, episodeId)
            stmt.bindText(2, campaignKey)
            stmt.bindText(3, bondType.name)
            stmt.step()
            stmt.getLong(0)
        }
        if (found != 1L) {
            throw IllegalStateException("Migration 12->13 dangling repair episode id=$episodeId campaign=$campaignKey")
        }
    }

    val fkErrors = mutableListOf<String>()
    connection.prepare("PRAGMA foreign_key_check").use { stmt ->
        while (stmt.step()) fkErrors += stmt.getText(0)
    }
    if (fkErrors.isNotEmpty()) {
        throw IllegalStateException("Migration 12->13 foreign_key_check failed: $fkErrors")
    }
    val integrity = connection.prepare("PRAGMA integrity_check").use { stmt ->
        if (stmt.step()) stmt.getText(0) else "empty"
    }
    if (integrity != "ok") {
        throw IllegalStateException("Migration 12->13 integrity_check failed: $integrity")
    }

    // Step 8: Swap tables, drop staging/old tables, create exact Room v13 indices.
    connection.execSQL("DROP TABLE special_relations")
    connection.execSQL("DROP TABLE relationships")
    connection.execSQL("DROP TABLE _v13_sr_episode_map")
    connection.execSQL("ALTER TABLE relationships_v13 RENAME TO relationships")

    connection.execSQL(
        "CREATE INDEX index_relationships_campaign_key_is_reverted_game_day " +
            "ON relationships (campaign_key, is_reverted, game_day)",
    )
    connection.execSQL(
        "CREATE INDEX index_relationships_campaign_key_hero_a_id_hero_b_id_is_reverted_game_day " +
            "ON relationships (campaign_key, hero_a_id, hero_b_id, is_reverted, game_day)",
    )
    connection.execSQL(
        "CREATE INDEX index_bond_evidence_edges_campaign_key_owner_id_source_slot_is_reverted_ended_day " +
            "ON bond_evidence_edges (campaign_key, owner_id, source, slot, is_reverted, ended_day)",
    )
    connection.execSQL(
        "CREATE INDEX index_bond_evidence_edges_campaign_key_target_id_is_reverted_ended_day " +
            "ON bond_evidence_edges (campaign_key, target_id, is_reverted, ended_day)",
    )
    connection.execSQL(
        "CREATE INDEX index_bond_evidence_edges_campaign_key_observed_day " +
            "ON bond_evidence_edges (campaign_key, observed_day)",
    )
    connection.execSQL(
        "CREATE INDEX index_bond_evidence_edges_campaign_key_is_reverted_ended_day " +
            "ON bond_evidence_edges (campaign_key, is_reverted, ended_day)",
    )
    connection.execSQL(
        "CREATE INDEX index_bond_evidence_coverage_campaign_key_owner_id_source_slot_is_reverted_observed_day_id " +
            "ON bond_evidence_coverage (campaign_key, owner_id, source, slot, is_reverted, observed_day, id)",
    )
    connection.execSQL(
        "CREATE INDEX index_bond_evidence_coverage_campaign_key_is_reverted_observed_day " +
            "ON bond_evidence_coverage (campaign_key, is_reverted, observed_day)",
    )
    connection.execSQL(
        "CREATE INDEX index_social_bonds_campaign_key_hero_a_id_hero_b_id_is_reverted_status " +
            "ON social_bonds (campaign_key, hero_a_id, hero_b_id, is_reverted, status)",
    )
    connection.execSQL(
        "CREATE INDEX index_social_bonds_campaign_key_hero_a_id_is_reverted_status " +
            "ON social_bonds (campaign_key, hero_a_id, is_reverted, status)",
    )
    connection.execSQL(
        "CREATE INDEX index_social_bonds_campaign_key_hero_b_id_is_reverted_status " +
            "ON social_bonds (campaign_key, hero_b_id, is_reverted, status)",
    )
    connection.execSQL(
        "CREATE INDEX index_social_bonds_campaign_key_is_reverted_started_day " +
            "ON social_bonds (campaign_key, is_reverted, started_day)",
    )
    connection.execSQL(
        "CREATE INDEX index_social_bonds_campaign_key_is_reverted_ended_day " +
            "ON social_bonds (campaign_key, is_reverted, ended_day)",
    )
    connection.execSQL(SOCIAL_BONDS_ACTIVE_INSERT_TRIGGER_SQL)
    connection.execSQL(SOCIAL_BONDS_ACTIVE_UPDATE_TRIGGER_SQL)
}

/**
 * Resolves overlapping directed v12 rows for one `(campaignKey, isReverted, heroA, heroB)` branch
 * by sweeping `[startedDay, endedDay ?: ∞)` elementary segments and picking at most one winning
 * claim per segment (`SPOUSE > BELOVED > LOVER > SWORN_BOND`, then ACTIVE, source, startedDay, id).
 * Adjacent compatible segments are merged; zero-length `ENDED` history rows are preserved.
 */
private fun resolveBranchEpisodes(branch: BranchKey, rows: List<LegacySpecialRow>): List<MergedEpisode> {
    val result = mutableListOf<MergedEpisode>()
    val zeroLength = rows.filter { it.status == SocialBondStatus.ENDED && it.endedDay == it.startedDay }
    for (row in zeroLength.sortedWith(compareBy({ it.startedDay }, { it.id }))) {
        val match = result.firstOrNull { ep ->
            ep.bondType == row.bondType &&
                ep.source == row.source &&
                ep.status == SocialBondStatus.ENDED &&
                ep.endReason == row.endReason &&
                ep.startedDay == row.startedDay &&
                ep.endedDay == row.endedDay
        }
        if (match != null) {
            match.oldIds += row.id
        } else {
            result += MergedEpisode(
                oldIds = mutableListOf(row.id),
                campaignKey = row.campaignKey,
                heroA = row.heroA,
                heroB = row.heroB,
                bondType = row.bondType,
                status = row.status,
                endReason = row.endReason,
                source = row.source,
                startedDay = row.startedDay,
                endedDay = row.endedDay,
                isReverted = row.isReverted,
            )
        }
    }

    val positive = rows.filter { (it.endedDay ?: Int.MAX_VALUE) > it.startedDay }
    if (positive.isEmpty()) return result

    val points = sortedSetOf<Int>()
    for (row in positive) {
        points += row.startedDay
        points += (row.endedDay ?: Int.MAX_VALUE)
    }
    val orderedPoints = points.toList()
    val winnerRank = compareBy<LegacySpecialRow> { it.bondType.priorityRank() }
        .thenBy { if (it.status == SocialBondStatus.ACTIVE) 1 else 0 }
        .thenBy { sourceRank(it.source) }
        .thenByDescending { it.startedDay }
        .thenByDescending { it.id }

    val positiveEpisodes = mutableListOf<MergedEpisode>()
    for (idx in 0 until orderedPoints.lastIndex) {
        val t0 = orderedPoints[idx]
        val t1 = orderedPoints[idx + 1]
        val covering = positive.filter { it.startedDay <= t0 && (it.endedDay ?: Int.MAX_VALUE) >= t1 }
        if (covering.isEmpty()) continue
        val winner = covering.maxWith(winnerRank)
        val segStatus = if (t1 == Int.MAX_VALUE) winner.status else SocialBondStatus.ENDED
        val segEndedDay = if (t1 == Int.MAX_VALUE) null else t1
        val segEndReason = if (segStatus == SocialBondStatus.ENDED) {
            if (winner.endedDay == t1) winner.endReason else SocialBondEndReason.SUPERSEDED
        } else {
            null
        }
        val winnerCoveringIds = covering
            .filter { it.bondType == winner.bondType && it.source == winner.source && it.status == winner.status }
            .map { it.id }

        val prev = positiveEpisodes.lastOrNull()
        if (prev != null &&
            prev.endedDay == t0 &&
            prev.bondType == winner.bondType &&
            prev.source == winner.source &&
            ((prev.status == segStatus && prev.endReason == segEndReason) ||
                (prev.endReason == SocialBondEndReason.SUPERSEDED && segStatus == SocialBondStatus.ACTIVE))
        ) {
            prev.status = segStatus
            prev.endedDay = segEndedDay
            prev.endReason = segEndReason
            prev.oldIds += winnerCoveringIds
        } else {
            positiveEpisodes += MergedEpisode(
                oldIds = winnerCoveringIds.toMutableList(),
                campaignKey = branch.campaignKey,
                heroA = branch.heroA,
                heroB = branch.heroB,
                bondType = winner.bondType,
                status = segStatus,
                endReason = segEndReason,
                source = winner.source,
                startedDay = t0,
                endedDay = segEndedDay,
                isReverted = branch.isReverted,
            )
        }
    }

    result += positiveEpisodes
    return result
}

private fun sourceRank(source: SocialBondSource): Int = when (source) {
    SocialBondSource.NATIVE -> 2
    SocialBondSource.SIMULATION -> 1
    SocialBondSource.LEGACY -> 0
}

private fun markInvalidatedPayload(root: JsonObject?, reason: String): String {
    val base = root ?: buildJsonObject {}
    return JsonObject(
        base + ("_invalidated" to JsonPrimitive(true)) + ("_invalidatedReason" to JsonPrimitive(reason)),
    ).toString()
}

private suspend fun insertSocialBond(connection: SQLiteConnection, ep: MergedEpisode): Long {
    connection.prepare(
        """INSERT INTO social_bonds (
               campaign_key, hero_a_id, hero_b_id, bond_type, status, source, started_day, ended_day, end_reason, native_confirmed_game_day, is_reverted
           ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?)""",
    ).use { stmt ->
        stmt.bindText(1, ep.campaignKey)
        stmt.bindText(2, ep.heroA)
        stmt.bindText(3, ep.heroB)
        stmt.bindText(4, ep.bondType.name)
        stmt.bindText(5, ep.status.name)
        stmt.bindText(6, ep.source.name)
        stmt.bindLong(7, ep.startedDay.toLong())
        if (ep.endedDay == null) stmt.bindNull(8) else stmt.bindLong(8, ep.endedDay!!.toLong())
        if (ep.endReason == null) stmt.bindNull(9) else stmt.bindText(9, ep.endReason!!.name)
        stmt.bindLong(10, if (ep.isReverted) 1L else 0L)
        stmt.step()
    }
    return queryLong(connection, "SELECT last_insert_rowid()")
}

private suspend fun insertEpisodeMap(connection: SQLiteConnection, row: EpisodeMapRow) {
    connection.prepare(
        """INSERT INTO _v13_sr_episode_map (
               old_row_id, campaign_key, hero_a_id, hero_b_id, bond_type, episode_id, started_day, ended_day
           ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
    ).use { stmt ->
        stmt.bindLong(1, row.oldRowId)
        stmt.bindText(2, row.campaignKey)
        stmt.bindText(3, row.heroA)
        stmt.bindText(4, row.heroB)
        stmt.bindText(5, row.bondType.name)
        stmt.bindLong(6, row.episodeId)
        stmt.bindLong(7, row.startedDay.toLong())
        if (row.endedDay == null) stmt.bindNull(8) else stmt.bindLong(8, row.endedDay.toLong())
        stmt.step()
    }
}

private suspend fun queryLong(connection: SQLiteConnection, sql: String): Long =
    connection.prepare(sql).use { stmt -> if (stmt.step()) stmt.getLong(0) else 0L }
