package io.github.hvtklab.heroai.server.api.route

import io.github.hvtklab.heroai.server.logging.DiagLog
import io.github.hvtklab.heroai.server.service.BridgeSessionConflict
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.respond
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal suspend fun ApplicationCall.bridgeRoute(action: suspend () -> Unit) {
    try {
        action()
    } catch (conflict: BridgeSessionConflict) {
        DiagLog.bridge.debug(
            DiagLog.line(
                "http_conflict",
                "method" to request.httpMethod.value,
                "path" to request.path(),
                "reason" to conflict.reason,
                "currentEpoch" to conflict.currentEpoch,
            ),
        )
        respond(
            HttpStatusCode.Conflict,
            buildJsonObject {
                put("error", conflict.reason)
                conflict.currentEpoch?.let { put("currentEpoch", it) }
            },
        )
    }
}
