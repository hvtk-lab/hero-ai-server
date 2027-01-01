package io.github.hvtklab.heroai.server

import io.github.hvtklab.heroai.server.api.config.heroAiModule
import io.github.hvtklab.heroai.server.domain.social.feature.battle.BattleBondProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.decay.MonthlyDecayProcessor
import io.github.hvtklab.heroai.server.domain.social.feature.interaction.DailySocialProcessor
import io.github.hvtklab.heroai.server.domain.social.settings.SocialSettingsStore
import io.github.hvtklab.heroai.server.infra.database.HeroAiDatabase
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.SqlDiagnostics
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import io.github.hvtklab.heroai.server.logging.DiagLog
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.SQLiteDriver
import io.github.hvtklab.heroai.server.service.CommandQueueService
import io.github.hvtklab.heroai.server.service.GameEventProcessor
import io.github.hvtklab.heroai.server.service.ScenarioProofStore
import io.github.hvtklab.heroai.server.service.SessionService
import io.github.hvtklab.heroai.server.service.SocialOverviewService
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.io.File
import kotlinx.coroutines.runBlocking

private const val DEFAULT_PORT = 18420

fun main(args: Array<String>) {
    val port = parseArg(args, "--port")?.toIntOrNull() ?: DEFAULT_PORT
    val dbPath = parseArg(args, "--db") ?: defaultDbPath()
    val dashboardDirectory = parseArg(args, "--dashboard-dir")?.let(::File)

    val diagnostics = if (DiagLog.sql.isDebugEnabled) SqlDiagnostics(BundledSQLiteDriver()) else null
    val database = initializeDatabase(dbPath, diagnostics ?: BundledSQLiteDriver())
    val transactionRunner = RoomTransactionRunner(database, diagnostics)
    val scenarioProofs = ScenarioProofStore()
    val sessionService = SessionService(
        campaignDao = database.campaignDao(),
        memoryDao = database.memoryDao(),
        relationshipDao = database.relationshipDao(),
        pendingCommandDao = database.pendingCommandDao(),
        transactionRunner = transactionRunner,
        pendingChoiceDao = database.pendingChoiceDao(),
        bridgeSessionDao = database.bridgeSessionDao(),
        bondEvidenceDao = database.bondEvidenceDao(),
        socialBondDao = database.socialBondDao(),
        familyEvidenceDao = database.familyEvidenceDao(),
        organizationEvidenceDao = database.organizationEvidenceDao(),
        heroDirectoryDao = database.heroDirectoryDao(),
        nativeOutgoingBaselineDao = database.nativeOutgoingBaselineDao(),
        onCampaignReset = { scenarioProofs.clear() },
    )
    val socialSettingsStore = SocialSettingsStore()
    val gameEventProcessor = GameEventProcessor(
        campaignDao = database.campaignDao(),
        memoryDao = database.memoryDao(),
        relationshipDao = database.relationshipDao(),
        pendingCommandDao = database.pendingCommandDao(),
        battleBondProcessor = BattleBondProcessor(),
        dailySocialProcessor = DailySocialProcessor(),
        monthlyDecayProcessor = MonthlyDecayProcessor(),
        transactionRunner = transactionRunner,
        socialSettingsStore = socialSettingsStore,
        pendingChoiceDao = database.pendingChoiceDao(),
        bridgeSessionDao = database.bridgeSessionDao(),
        playerCrushDao = database.playerCrushDao(),
        bondEvidenceDao = database.bondEvidenceDao(),
        socialBondDao = database.socialBondDao(),
        familyEvidenceDao = database.familyEvidenceDao(),
        organizationEvidenceDao = database.organizationEvidenceDao(),
        heroDirectoryDao = database.heroDirectoryDao(),
        nativeOutgoingBaselineDao = database.nativeOutgoingBaselineDao(),
        scenarioProofs = scenarioProofs,
    )
    val commandQueueService = CommandQueueService(
        socialBonds = database.socialBondDao(), relationships = database.relationshipDao(),
        pendingCommandDao = database.pendingCommandDao(),
        transactionRunner = transactionRunner,
        bridgeSessionDao = database.bridgeSessionDao(),
        campaignDao = database.campaignDao(),
    )
    val socialOverviewService = SocialOverviewService(
        sessionService, database.bridgeSessionDao(), database.relationshipDao(), database.memoryDao(), transactionRunner,
        database.playerCrushDao(), database.socialBondDao(), database.familyEvidenceDao(),
        scenarioProfileProvider = scenarioProofs::profileFor,
        organizationEvidenceDao = database.organizationEvidenceDao(),
        heroDirectoryDao = database.heroDirectoryDao(),
        bondEvidenceDao = database.bondEvidenceDao(),
    )
    val server = embeddedServer(CIO, host = "127.0.0.1", port = port) {
        heroAiModule(
            sessionService = sessionService,
            gameEventProcessor = gameEventProcessor,
            commandQueueService = commandQueueService,
            socialOverviewService = socialOverviewService,
            dashboardDirectory = dashboardDirectory,
            socialSettingsStore = socialSettingsStore,
        )
    }
    if ("--stop-on-stdin-close" !in args) {
        server.start(wait = true)
        return
    }

    server.start(wait = false)
    try {
        // Only the launching host holds the write end of this pipe.
        System.`in`.transferTo(java.io.OutputStream.nullOutputStream())
    } finally {
        server.stop(1_000, 5_000)
    }
}

private fun initializeDatabase(dbPath: String, driver: SQLiteDriver): HeroAiDatabase {
    val database = openHeroAiDatabase(dbPath, driver)
    Runtime.getRuntime().addShutdownHook(
        Thread {
            database.close()
        },
    )

    // Room opens lazily. Finish migrations before binding the HTTP listener.
    runBlocking { database.bridgeSessionDao().active() }
    return database
}

private fun parseArg(args: Array<String>, flag: String): String? {
    val index = args.indexOf(flag)
    return if (index >= 0 && index + 1 < args.size) args[index + 1] else null
}

private fun defaultDbPath(): String {
    val localAppData = System.getenv("LOCALAPPDATA")
        ?: System.getProperty("user.home")
    return File(localAppData, "HVTKLab/hero-ai-server/data/memory.db").absolutePath
}
