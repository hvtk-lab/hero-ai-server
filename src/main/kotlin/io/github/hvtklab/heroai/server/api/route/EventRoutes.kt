package io.github.hvtklab.heroai.server.api.route

import io.github.hvtklab.heroai.contract.event.BridgeSendEventsRequest
import io.github.hvtklab.heroai.contract.event.ServerEventAckResponse
import io.github.hvtklab.heroai.server.service.EventIngestionResult
import io.github.hvtklab.heroai.server.service.EventIngestionService
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post

fun Route.eventRoutes(eventIngestionService: EventIngestionService) {
    post("/api/v1/events/batch") {
        val request = call.receive<BridgeSendEventsRequest>()
        call.bridgeRoute {
        when (val result = eventIngestionService.ingest(request)) {
            is EventIngestionResult.Accepted -> call.respond(
                HttpStatusCode.Accepted,
                ServerEventAckResponse(
                    accepted = true,
                    processedEvents = result.processedEvents,
                    queuedCommands = result.queuedCommands,
                ),
            )

            EventIngestionResult.UnknownCampaign -> call.respond(
                HttpStatusCode.NotFound,
                mapOf("error" to "unknown_campaign"),
            )
        }
        }
    }
}
