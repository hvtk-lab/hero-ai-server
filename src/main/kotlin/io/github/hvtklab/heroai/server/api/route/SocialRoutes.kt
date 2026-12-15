package io.github.hvtklab.heroai.server.api.route

import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettings
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettingsStore
import io.github.hvtklab.heroai.server.logging.DiagLog
import io.github.hvtklab.heroai.server.service.SocialOverviewService
import io.ktor.http.HttpStatusCode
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
        val query = call.request.queryParameters
        val campaignKey = query["campaignKey"]
        val epoch = query["sessionEpoch"]?.toLongOrNull()
        if (campaignKey.isNullOrBlank() || epoch == null) {
            DiagLog.session.warn(
                DiagLog.line(
                    "social_journal_rejected",
                    "reason" to "missing_or_invalid_session",
                    "path" to call.request.path(),
                ),
            )
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "missing_or_invalid_session"))
            return@get
        }

        val heroId = query["heroId"]?.takeIf { it.isNotBlank() }?.let(::HeroId)
        call.bridgeRoute { call.respond(service.journal(campaignKey, epoch, heroId)) }
    }

    post("/api/v1/social/journal") {
        val query = call.request.queryParameters
        val campaignKey = query["campaignKey"]
        val epoch = query["sessionEpoch"]?.toLongOrNull()
        if (campaignKey.isNullOrBlank() || epoch == null) {
            DiagLog.session.warn(
                DiagLog.line(
                    "social_journal_rejected",
                    "reason" to "missing_or_invalid_session",
                    "path" to call.request.path(),
                ),
            )
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "missing_or_invalid_session"))
            return@post
        }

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
        call.bridgeRoute { call.respond(service.journal(campaignKey, epoch, null, participantIds)) }
    }
}

fun Route.socialSettingsRoutes(settingsStore: SocialSettingsStore) {
    get("/api/v1/social/settings") { call.respond(settingsStore.current()) }

    put("/api/v1/social/settings") {
        val updated = settingsStore.update(call.receive<SocialSettings>())
        call.respond(updated)
    }
}
