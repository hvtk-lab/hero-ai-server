package io.github.hvtklab.heroai.server.logging

import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DiagLogTest {
    @Test
    fun simpleLoggerPropertiesConfiguresStderrAndInfoLevelInProduction() {
        val stream = DiagLog::class.java.classLoader.getResourceAsStream("simplelogger.properties")
        assertNotNull(stream, "simplelogger.properties must exist in classpath")
        val props = Properties().apply { stream.use { load(it) } }

        assertEquals("System.err", props.getProperty("org.slf4j.simpleLogger.logFile"))
        assertEquals("info", props.getProperty("org.slf4j.simpleLogger.defaultLogLevel"))
        assertEquals("info", props.getProperty("org.slf4j.simpleLogger.log.HVTK-Social"))
        assertEquals("info", props.getProperty("org.slf4j.simpleLogger.log.HVTK-Bridge"))
        assertEquals("info", props.getProperty("org.slf4j.simpleLogger.log.HVTK-Session"))

        assertTrue(DiagLog.social.isInfoEnabled)
        assertTrue(DiagLog.bridge.isInfoEnabled)
        assertTrue(DiagLog.session.isInfoEnabled)
        assertTrue(DiagLog.social.isWarnEnabled)
    }

    @Test
    fun lineFormatsSingleLineKeyValueFieldsAndQuotesUnsafeValues() {
        val formatted = DiagLog.line(
            "proposal_prompt_queued",
            "commandId" to "cmd-1",
            "npcName" to "Zhao Yun",
            "note" to "line1\nline2=\"quoted\"",
            "empty" to "",
            "missing" to null,
        )

        assertFalse('\n' in formatted)
        assertFalse('\r' in formatted)
        assertEquals(
            "proposal_prompt_queued commandId=cmd-1 npcName=\"Zhao Yun\" note=\"line1 line2=\\\"quoted\\\"\" empty=\"\" missing=null",
            formatted,
        )
    }
}
