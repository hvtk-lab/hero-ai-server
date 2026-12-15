package io.github.hvtklab.heroai.server.api.route

import io.github.hvtklab.heroai.contract.bridge.command.BridgeCommandAckRequest
import io.github.hvtklab.heroai.contract.common.id.CampaignKey
import io.github.hvtklab.heroai.server.logging.DiagLog
import io.github.hvtklab.heroai.server.service.CommandQueueService
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post

fun Route.commandRoutes(commandQueueService: CommandQueueService) {
    get("/api/v1/commands") {
        val campaignKey = call.request.queryParameters["campaignKey"]?.trim()
        if (campaignKey.isNullOrEmpty()) {
            DiagLog.bridge.warn(DiagLog.line("command_poll_rejected", "reason" to "missing_campaign_key"))
            call.respond(
                HttpStatusCode.BadRequest,
                mapOf("error" to "missing_campaign_key"),
            )
            return@get
        }

        val epoch = call.request.queryParameters["sessionEpoch"]
        val parsedEpoch = epoch?.toLongOrNull()
        if (epoch != null && parsedEpoch == null) {
            DiagLog.bridge.warn(
                DiagLog.line(
                    "command_poll_rejected",
                    "reason" to "invalid_epoch",
                    "campaignKey" to campaignKey,
                    "rawEpoch" to epoch,
                ),
            )
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_epoch"))
            return@get
        }
        call.bridgeRoute {
            val batch = commandQueueService.poll(CampaignKey(campaignKey), parsedEpoch)
            call.respond(HttpStatusCode.OK, batch)
        }
    }

    post("/api/v1/commands/ack") {
        val request = call.receive<BridgeCommandAckRequest>()
        call.bridgeRoute {
            val ackedCount = commandQueueService.ack(request)
            call.respond(HttpStatusCode.OK, mapOf("acked" to ackedCount))
        }
    }
}
