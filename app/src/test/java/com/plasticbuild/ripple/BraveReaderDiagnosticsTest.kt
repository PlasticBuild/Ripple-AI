package com.plasticbuild.ripple

import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class BraveReaderDiagnosticsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun setup() {
        DebugDiagnostics.resetMemoryForTest()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
    }
    @After fun cleanup() {
        DebugDiagnostics.setEnabled(app, false)
        DebugDiagnostics.awaitDiskForTest(); DebugDiagnostics.resetMemoryForTest()
    }
    @Test fun defaultsOffAndUnrecognizedWebsiteFieldsCannotBecomeReportText() {
        val disabled = BraveReaderDiagnostics(app, false)
        disabled.waiting("question"); disabled.timedOut()
        assertEquals(0, DebugDiagnostics.status.value.events)
        assertTrue(app.getSharedPreferences("circle_custom", 0).all.isEmpty())
        DebugDiagnostics.setEnabled(app, true); DebugDiagnostics.clear(app)
        val enabled = BraveReaderDiagnostics(app, false)
        val marker = "PRIVATE_QUERY_OR_URL_MUST_NOT_BE_RECORDED"
        enabled.waiting(marker); enabled.waiting("round")
        enabled.finished(DiagnosticEvent.BRAVE_READ_COMPLETE)
        val text = requireNotNull(DebugDiagnostics.preview(app, "")).text
        assertFalse(text.contains(marker)); assertTrue(text.contains("event=BRAVE_WAIT_ROUND"))
        assertTrue(text.contains("event=BRAVE_READ_COMPLETE"))
        assertEquals(3, DebugDiagnostics.status.value.events)
    }
    @Test fun repeatedPollingIsBoundedAndTimeoutReportsActualLastWaitOnce() {
        DebugDiagnostics.setEnabled(app, true); DebugDiagnostics.clear(app)
        val reader = BraveReaderDiagnostics(app, false)
        repeat(400) { reader.waitingForFirstCallback(); reader.waiting("question"); reader.waiting("completion") }
        reader.waiting("question"); reader.timedOut(); reader.timedOut()
        reader.finished(DiagnosticEvent.BRAVE_READ_COMPLETE); reader.waiting("answer")
        val text = requireNotNull(DebugDiagnostics.preview(app, "")).text
        val codes = text.lineSequence().filter { it.startsWith("n=") }.map {
            Regex("event=([A-Z_]+)").find(it)!!.groupValues[1]
        }.toList()
        assertEquals(6, codes.size)
        assertEquals(listOf("BRAVE_WAIT_QUESTION", "BRAVE_READ_TIMEOUT"), codes.takeLast(2))
        assertFalse(codes.contains("BRAVE_READ_COMPLETE"))
    }
    @Test fun privateRequestsAndPrivateLeasesNeverRecordReaderCheckpoints() {
        DebugDiagnostics.setEnabled(app, true); DebugDiagnostics.clear(app)
        val privateReader = BraveReaderDiagnostics(app, true)
        privateReader.waiting("answer"); privateReader.timedOut()
        assertEquals(0, DebugDiagnostics.status.value.events)
        val lease = DebugDiagnostics.beginPrivate(app)
        try {
            val publicReader = BraveReaderDiagnostics(app, false)
            publicReader.waiting("question"); publicReader.timedOut()
            assertEquals(0, DebugDiagnostics.status.value.events)
            assertNull(DebugDiagnostics.preview(app, ""))
        } finally { lease.close() }
    }
}
