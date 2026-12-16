package io.github.hvtklab.heroai.server.api.route

import io.github.hvtklab.heroai.contract.session.BridgeSyncSessionRequest
import io.github.hvtklab.heroai.server.service.SessionService
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post

fun Route.sessionRoutes(sessionService: SessionService) {
    post("/api/v1/session/sync") {
        val request = call.receive<BridgeSyncSessionRequest>()
        call.bridgeRoute { call.respond(sessionService.syncSession(request)) }
    }
}
