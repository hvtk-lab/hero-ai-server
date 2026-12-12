package io.github.hvtklab.heroai.server.api.route

import io.github.hvtklab.heroai.server.service.SessionService
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable

@Serializable
internal data class ServerIdentity(
    val application: String,
    val version: String,
    val protocolVersion: Int,
    val status: String,
)

fun Route.healthRoutes() {
    val identity = ServerIdentity(
        application = "hero-ai-server",
        version = SessionService.BUILD_VERSION,
        protocolVersion = SessionService.PROTOCOL_VERSION,
        status = "ready",
    )
    get("/ready") {
        call.respond(identity)
    }
    get("/health") {
        call.respond(mapOf("status" to "ok"))
    }
}
