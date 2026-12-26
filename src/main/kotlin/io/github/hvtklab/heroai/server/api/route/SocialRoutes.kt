package io.github.hvtklab.heroai.server.api.route

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.social.crush.BridgeSetCrushRequest
import io.github.hvtklab.heroai.server.domain.memory.MemoryCategory
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettingsStore
import io.github.hvtklab.heroai.server.logging.DiagLog
import io.github.hvtklab.heroai.server.service.SocialOverviewService
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put

fun Route.socialRoutes(service: SocialOverviewService) {
    get("/api/v1/social/overview") { call.respond(service.overview()) }

    get("/api/v1/social/journal") {
        val (campaignKey, epoch) = call.requireSessionQuery() ?: return@get
        val heroId = call.request.queryParameters["heroId"]?.takeIf { it.isNotBlank() }?.let(::HeroId)
        val (limit, category) = call.parseJournalFilter() ?: return@get
        call.bridgeRoute { call.respond(service.journal(campaignKey, epoch, heroId, limit = limit, category = category)) }
    }

    post("/api/v1/social/journal") {
        val (campaignKey, epoch) = call.requireSessionQuery() ?: return@post
        val (limit, category) = call.parseJournalFilter() ?: return@post
        val participantIds = call.receive<List<String>>()
        if (participantIds.size > 10_000 || participantIds.any { it.isBlank() }) {
            DiagLog.session.warn(
                DiagLog.line(
                    "social_journal_rejected",
                    "reason" to "invalid_participant_ids",
                    "campaignKey" to campaignKey,
                    "count" to participantIds.size,
                ),
            )
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_participant_ids"))
            return@post
        }
        call.bridgeRoute { call.respond(service.journal(campaignKey, epoch, null, participantIds, limit = limit, category = category)) }
    }

    get("/api/v1/social/crushes") {
        val (campaignKey, epoch) = call.requireSessionQuery() ?: return@get
        call.bridgeRoute { call.respond(service.crushes(campaignKey, epoch)) }
    }

    put("/api/v1/social/crushes") {
        val (campaignKey, epoch) = call.requireSessionQuery() ?: return@put
        val request = call.receive<BridgeSetCrushRequest>()
        if (request.heroId.value.isBlank()) {
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_hero_id"))
            return@put
        }
        call.bridgeRoute {
            val result = service.setCrush(campaignKey, epoch, request.heroId, request.isCrush)
            if (result == null) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "cannot_crush_player"))
            } else {
                call.respond(result)
            }
        }
    }
}

private suspend fun ApplicationCall.requireSessionQuery(): Pair<String, Long>? {
    val query = request.queryParameters
    val campaignKey = query["campaignKey"]
    val epoch = query["sessionEpoch"]?.toLongOrNull()
    if (campaignKey.isNullOrBlank() || epoch == null) {
        DiagLog.session.warn(
            DiagLog.line(
                "social_journal_rejected",
                "reason" to "missing_or_invalid_session",
                "path" to request.path(),
            ),
        )
        respond(HttpStatusCode.BadRequest, mapOf("error" to "missing_or_invalid_session"))
        return null
    }
    return campaignKey to epoch
}

private suspend fun ApplicationCall.parseJournalFilter(): Pair<Int, MemoryCategory?>? {
    val query = request.queryParameters
    val rawLimit = query["limit"]
    val limit = if (rawLimit.isNullOrBlank()) {
        SocialOverviewService.DEFAULT_JOURNAL_LIMIT
    } else {
        rawLimit.toIntOrNull()?.takeIf { it > 0 } ?: run {
            respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_limit"))
            return null
        }
    }
    val rawCategory = query["category"]
    val category = if (rawCategory.isNullOrBlank()) {
        null
    } else {
        MemoryCategory.entries.firstOrNull { it.name.equals(rawCategory.trim(), ignoreCase = true) } ?: run {
            respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_category"))
            return null
        }
    }
    return limit to category
}

fun Route.socialSettingsRoutes(settingsStore: SocialSettingsStore) {
    get("/api/v1/social/settings") { call.respond(settingsStore.current()) }

    put("/api/v1/social/settings") {
        val updated = settingsStore.update(call.receive<SocialSettings>())
        call.respond(updated)
    }
}
