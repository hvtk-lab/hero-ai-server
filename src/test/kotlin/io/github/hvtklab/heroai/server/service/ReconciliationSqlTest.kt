package io.github.hvtklab.heroai.server.service

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.hvtklab.heroai.contract.command.SetRelationCommand
import io.github.hvtklab.heroai.contract.common.id.CommandId
import io.github.hvtklab.heroai.contract.common.id.HeroId
import io.github.hvtklab.heroai.contract.social.model.BondType
import io.github.hvtklab.heroai.contract.social.model.HeroPair
import io.github.hvtklab.heroai.contract.social.model.RelationStage
import io.github.hvtklab.heroai.server.infra.database.RoomTransactionRunner
import io.github.hvtklab.heroai.server.infra.database.SqlDiagnostics
import io.github.hvtklab.heroai.server.infra.database.SqlStatementCounts
import io.github.hvtklab.heroai.server.infra.database.openHeroAiDatabase
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class ReconciliationSqlTest {
    @Test
    fun simulationAndLocalRepairReadsStayConstantAcrossPairCounts() = runTest {
        val path = Files.createTempDirectory("reconciliation-sql").toFile()
        val diagnostics = SqlDiagnostics(BundledSQLiteDriver())
        val database = openHeroAiDatabase(path.resolve("memory.db").absolutePath, diagnostics)
        try {
            val tx = RoomTransactionRunner(database)
            val dao = database.socialBondDao()
            for (size in listOf(1, 10, 100)) {
                val key = "campaign-$size"
                val pairs = (1..size).map { HeroPair(HeroId("a$it"), HeroId("b$it")) }
                suspend fun applyCommands(failAfterFirstPair: Boolean = false) = tx.inTransaction {
                    val index = SimulationBondIndex(dao.findAllByCampaign(key))
                    for ((n, pair) in pairs.withIndex()) {
                        assertTrue(index.record(dao, key, 100, SetRelationCommand(CommandId("sworn-$n"), pair, BondType.SWORN_BOND)))
                        assertTrue(index.record(dao, key, 101, SetRelationCommand(CommandId("lover-$n"), pair, BondType.LOVER)))
                        assertFalse(index.record(dao, key, 102, SetRelationCommand(CommandId("lower-$n"), pair, BondType.SWORN_BOND)))
                        check(!failAfterFirstPair) { "Roll back after the first pair's promotion" }
                    }
                }
                assertFailsWith<IllegalStateException> { applyCommands(failAfterFirstPair = true) }
                assertTrue(dao.findAllByCampaign(key).isEmpty())
                val simulation = SqlStatementCounts()
                diagnostics.measure(simulation) { applyCommands() }
                assertEquals(1, simulation.readsFrom("social_bonds"))
                val active = dao.findActiveByCampaign(key)
                assertEquals(size, active.size)
                assertTrue(active.all { it.id > 0 && it.bondType == BondType.LOVER })

                val repairs = SqlStatementCounts()
                diagnostics.measure(repairs) {
                    tx.inTransaction {
                        for (row in active) {
                            val repair = KinshipRepair(BondType.LOVER, listOf(row.id), stageA = RelationStage.NONE,
                                stageB = RelationStage.NONE, direct = true)
                            assertTrue(repair.finishFromSnapshot(103, listOf(row), null, dao, database.relationshipDao()))
                        }
                    }
                }
                assertEquals(0, repairs.readsFrom("social_bonds") + repairs.readsFrom("relationships"))
                assertTrue(dao.findActiveByCampaign(key).isEmpty())
            }
        } finally {
            database.close()
            path.deleteRecursively()
        }
    }
}
