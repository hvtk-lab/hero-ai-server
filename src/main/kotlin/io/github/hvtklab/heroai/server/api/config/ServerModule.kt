package io.github.hvtklab.heroai.server.api.config

import io.github.hvtklab.heroai.contract.ContractJson
import io.github.hvtklab.heroai.server.api.route.commandRoutes
import io.github.hvtklab.heroai.server.api.route.eventRoutes
import io.github.hvtklab.heroai.server.api.route.readinessRoutes
import io.github.hvtklab.heroai.server.api.route.sessionRoutes
import io.github.hvtklab.heroai.server.api.route.socialRoutes
import io.github.hvtklab.heroai.server.api.route.socialSettingsRoutes
import io.github.hvtklab.heroai.server.api.route.statusRoutes
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettingsStore
import io.github.hvtklab.heroai.server.service.CommandQueueService
import io.github.hvtklab.heroai.server.service.EventIngestionService
import io.github.hvtklab.heroai.server.service.SessionService
import io.github.hvtklab.heroai.server.service.SocialOverviewService
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.http.content.staticFiles
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import java.io.File

fun Application.heroAiModule(
    sessionService: SessionService,
    eventIngestionService: EventIngestionService,
    commandQueueService: CommandQueueService,
    socialOverviewService: SocialOverviewService? = null,
    dashboardDirectory: File? = null,
    socialSettingsStore: SocialSettingsStore? = null,
) {
    install(ContentNegotiation) {
        json(ContractJson)
    }

    routing {
        readinessRoutes()
        sessionRoutes(sessionService)
        statusRoutes(sessionService)
        eventRoutes(eventIngestionService)
        commandRoutes(commandQueueService)
        socialOverviewService?.let { socialRoutes(it) }
        socialSettingsStore?.let { socialSettingsRoutes(it) }
        dashboardDirectory?.let { staticFiles("/dashboard", it) }
    }
}
