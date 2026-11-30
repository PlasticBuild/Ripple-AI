package com.plasticbuild.ripple

import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HostAtomicFile::class])
class InferenceDebugDiagnosticsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun clear() {
        DebugDiagnostics.resetMemoryForTest()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        File(app.noBackupFilesDir, "diagnostics/events-v1.bin").delete()
    }
    @After fun finish() {
        DebugDiagnostics.setEnabled(app, false); DebugDiagnostics.awaitDiskForTest(); DebugDiagnostics.resetMemoryForTest()
    }

    @Test fun actualTypedMetricsAndSingleFirstAnswerEventPersistWithoutAnyResponseContent() {
        DebugDiagnostics.setEnabled(app, true)
        val ticket = requireNotNull(DebugDiagnostics.beginLocal(app, true))
        DebugDiagnostics.dispatch(ticket, RustInferenceWorkerProfile.FAST, RustInferenceWorkerBackend.AUTOMATIC)
        DebugDiagnostics.observe(ticket, RustInferenceWorkerObservation(RustInferenceWorkerStage.LOAD_START))
        DebugDiagnostics.observe(ticket, RustInferenceWorkerObservation(RustInferenceWorkerStage.LOAD_END, 23, RustInferenceLoadedBackend.VULKAN))
        DebugDiagnostics.observe(ticket, RustInferenceWorkerObservation(RustInferenceWorkerStage.GENERATE_START))
        repeat(20) { DebugDiagnostics.firstAnswerDelta(ticket) }
        DebugDiagnostics.finish(ticket, DiagnosticOutcome.SUCCESS, 1200, 64)
        val report = DebugDiagnostics.preview(app, "")!!.text
        assertEquals(1, Regex("event=INFERENCE_FIRST_ANSWER_DELTA ").findAll(report).count())
        val load = report.lineSequence().single { it.contains("event=INFERENCE_LOAD_END ") }
        assertTrue(load.contains("durationMs=23")); assertTrue(load.contains("loadedBackend=VULKAN"))
        val end = report.lineSequence().single { it.contains("event=INFERENCE_END ") }
        assertTrue(end.contains("promptTokens=1200 outputTokens=64"))
        assertTrue(end.contains("inferenceSequence=${ticket.sequence}"))
        assertTrue(report.contains("model=FAST requestedBackend=AUTOMATIC"))
        DebugDiagnostics.awaitDiskForTest()
        val disk = File(app.noBackupFilesDir, "diagnostics/events-v1.bin")
        assertTrue("Completed flush must create the journal; status=${DebugDiagnostics.status.value}", disk.isFile)
        val savedBytes = disk.readBytes()
        val saved = DiagnosticJournal().apply { configure(true, false) }
        assertTrue("Completed flush must write a strictly decodable journal; bytes=${savedBytes.size}", saved.restore(savedBytes))
        assertTrue("Saved rows must contain the latest success totals: ${saved.snapshot()}", saved.snapshot().any {
            it.event == DiagnosticEvent.INFERENCE_END && it.promptTokens == 1200 && it.outputTokens == 64
        })
        val preferences = app.getSharedPreferences("circle_custom", 0)
        assertTrue("Restart must retain enabled preference", preferences.getBoolean("debug_diagnostics_enabled", false))
        assertTrue("Restart must retain active recording preference", preferences.getBoolean("debug_diagnostics_recording", false))
        DebugDiagnostics.resetMemoryForTest()
        assertTrue("Test memory reset must not delete the saved journal", disk.isFile)
        assertArrayEquals("Test memory reset must not replace saved bytes", savedBytes, disk.readBytes())
        DebugDiagnostics.initialize(app)
        val restartedReport = DebugDiagnostics.preview(app, "")!!.text
        assertTrue("Restart report must retain saved totals; status=${DebugDiagnostics.status.value}\n$restartedReport",
            restartedReport.contains("promptTokens=1200 outputTokens=64"))
    }

    @Test fun aSecondCompletedFlushReplacesTheFirstJournalAndRetainsBothEvents() {
        DebugDiagnostics.setEnabled(app, true)
        DebugDiagnostics.record(app, DiagnosticEvent.APP_START)
        DebugDiagnostics.awaitDiskForTest()
        val disk = File(app.noBackupFilesDir, "diagnostics/events-v1.bin")
        val firstBytes = disk.readBytes()
        val first = DiagnosticJournal().apply { configure(true, false) }
        assertTrue(first.restore(firstBytes))
        assertTrue(first.snapshot().any { it.event == DiagnosticEvent.APP_START })
        assertFalse(first.snapshot().any { it.event == DiagnosticEvent.CTS_CONNECTED })

        // A real existing base file forces AtomicFile's replace-rename path.
        DebugDiagnostics.record(app, DiagnosticEvent.CTS_CONNECTED)
        DebugDiagnostics.awaitDiskForTest()
        val secondBytes = disk.readBytes()
        val second = DiagnosticJournal().apply { configure(true, false) }
        assertTrue(second.restore(secondBytes))
        assertFalse(firstBytes.contentEquals(secondBytes))
        assertTrue(second.snapshot().any { it.event == DiagnosticEvent.APP_START })
        assertTrue(second.snapshot().any { it.event == DiagnosticEvent.CTS_CONNECTED })
        assertFalse(DebugDiagnostics.status.value.storageUnavailable)
    }

    @Test fun disabledUnknownGhostAndRetiredEpochsCannotRecordTheNewFields() {
        assertNull(DebugDiagnostics.beginLocal(app, true))
        DebugDiagnostics.firstAnswerDelta(null)
        assertFalse(File(app.noBackupFilesDir, "diagnostics/events-v1.bin").exists())
        DebugDiagnostics.setEnabled(app, true)
        assertNull(DebugDiagnostics.beginLocal(app, false))
        val retired = requireNotNull(DebugDiagnostics.beginLocal(app, true))
        DebugDiagnostics.beginPrivate(app).close()
        DebugDiagnostics.observe(retired, RustInferenceWorkerObservation(RustInferenceWorkerStage.LOAD_END, 4, RustInferenceLoadedBackend.CPU))
        DebugDiagnostics.firstAnswerDelta(retired)
        DebugDiagnostics.finish(retired, DiagnosticOutcome.SUCCESS, 100, 10)
        assertEquals(0, DebugDiagnostics.status.value.events)
        assertFalse(DebugDiagnostics.preview(app, "")!!.text.contains("event=INFERENCE_LOAD_END"))
    }

    @Test fun dispatchRecordsOnlyAnAdmittedInRangeRequestedOutputLimit() {
        DebugDiagnostics.setEnabled(app, true)
        val limited = requireNotNull(DebugDiagnostics.beginLocal(app, true))
        DebugDiagnostics.dispatch(limited, RustInferenceWorkerProfile.FAST, RustInferenceWorkerBackend.CPU, 182)
        val unlimited = requireNotNull(DebugDiagnostics.beginLocal(app, true))
        DebugDiagnostics.dispatch(unlimited, RustInferenceWorkerProfile.FAST, RustInferenceWorkerBackend.CPU, 256)
        val outOfRange = requireNotNull(DebugDiagnostics.beginLocal(app, true))
        DebugDiagnostics.dispatch(outOfRange, RustInferenceWorkerProfile.FAST, RustInferenceWorkerBackend.CPU, 5000)
        val absent = requireNotNull(DebugDiagnostics.beginLocal(app, true))
        DebugDiagnostics.dispatch(absent, RustInferenceWorkerProfile.FAST, RustInferenceWorkerBackend.CPU)
        val dispatches = DebugDiagnostics.preview(app, "")!!.text.lineSequence().filter { it.contains("event=INFERENCE_DISPATCH ") }.toList()
        assertEquals(4, dispatches.size)
        assertTrue(dispatches[0].endsWith("requestedOutputTokens=182"))
        assertTrue(dispatches[1].endsWith("requestedOutputTokens=256"))
        assertTrue("Out-of-range is absent, not clamped or failing", dispatches[2].endsWith("requestedOutputTokens=-1"))
        assertTrue(dispatches[3].endsWith("requestedOutputTokens=-1"))
        DebugDiagnostics.awaitDiskForTest()
        val saved = DiagnosticJournal().apply { configure(true, false) }
        assertTrue(saved.restore(File(app.noBackupFilesDir, "diagnostics/events-v1.bin").readBytes()))
        assertEquals(listOf(182, 256, null, null), saved.snapshot().filter { it.event == DiagnosticEvent.INFERENCE_DISPATCH }.map { it.requestedOutputTokens })
    }

    @Test fun disabledGhostAndRetiredEpochsCannotRecordARequestedLimit() {
        DebugDiagnostics.dispatch(DebugDiagnostics.beginLocal(app, true), RustInferenceWorkerProfile.FAST, RustInferenceWorkerBackend.CPU, 182)
        assertFalse(File(app.noBackupFilesDir, "diagnostics/events-v1.bin").exists())
        DebugDiagnostics.setEnabled(app, true)
        assertNull("Ghost/private requests receive no ticket", DebugDiagnostics.beginLocal(app, false))
        val retired = requireNotNull(DebugDiagnostics.beginLocal(app, true))
        DebugDiagnostics.beginPrivate(app).close()
        DebugDiagnostics.dispatch(retired, RustInferenceWorkerProfile.FAST, RustInferenceWorkerBackend.CPU, 182)
        assertEquals(0, DebugDiagnostics.status.value.events)
        assertFalse(DebugDiagnostics.preview(app, "")!!.text.contains("requestedOutputTokens=182"))
    }

    @Test fun failedBeforeFirstAnswerHasNoInventedTokenCountsOrFirstDelta() {
        DebugDiagnostics.setEnabled(app, true)
        val ticket = requireNotNull(DebugDiagnostics.beginLocal(app, true))
        DebugDiagnostics.dispatch(ticket, RustInferenceWorkerProfile.QUALITY, RustInferenceWorkerBackend.CPU)
        DebugDiagnostics.observe(ticket, RustInferenceWorkerObservation(RustInferenceWorkerStage.LOAD_START))
        DebugDiagnostics.finish(ticket, DiagnosticOutcome.TIMEOUT)
        val report = DebugDiagnostics.preview(app, "")!!.text
        assertFalse(report.contains("event=INFERENCE_FIRST_ANSWER_DELTA "))
        val end = report.lineSequence().single { it.contains("event=INFERENCE_END ") }
        assertTrue(end.contains("result=TIMEOUT")); assertTrue(end.contains("promptTokens=-1 outputTokens=-1"))
    }

    @Test fun successTerminalClassesPersistCorrelatedAndNeverStoreRawWorkerReasons() {
        DebugDiagnostics.setEnabled(app, true)
        val inputs = listOf("length", "eos", "stop_sequence", "stop", "PRIVATE unknown reason https://private.invalid")
        val expected = listOf(DiagnosticEvent.INFERENCE_FINISH_OUTPUT_LIMIT,
            DiagnosticEvent.INFERENCE_FINISH_COMPLETED, DiagnosticEvent.INFERENCE_FINISH_COMPLETED,
            DiagnosticEvent.INFERENCE_FINISH_COMPLETED, DiagnosticEvent.INFERENCE_FINISH_UNKNOWN)
        val starts = inputs.map { raw ->
            val ticket = requireNotNull(DebugDiagnostics.beginLocal(app, true))
            DebugDiagnostics.finish(ticket, DiagnosticOutcome.SUCCESS, 10, 2, AssistantCompletionReason.fromWorker(raw))
            ticket.sequence
        }
        DebugDiagnostics.awaitDiskForTest()
        val restored = DiagnosticJournal().apply { configure(true, false) }
        assertTrue(restored.restore(File(app.noBackupFilesDir, "diagnostics/events-v1.bin").readBytes()))
        val finish = restored.snapshot().filter { it.event in expected }
        assertEquals(expected, finish.map { it.event }); assertEquals(starts, finish.map { it.inferenceSequence })
        val report = DebugDiagnostics.preview(app, "")!!.text
        assertFalse(report.contains(inputs.last())); assertFalse(report.contains("https://private.invalid"))
        val failed = requireNotNull(DebugDiagnostics.beginLocal(app, true))
        DebugDiagnostics.finish(failed, DiagnosticOutcome.TIMEOUT, completion = AssistantCompletionReason.OUTPUT_LIMIT)
        assertEquals(expected.size, DebugDiagnostics.preview(app, "")!!.text.lineSequence().count { it.contains("event=INFERENCE_FINISH_") })
    }

    @Test fun disabledUnknownAndRetiredOwnersCannotPublishTerminalEvents() {
        DebugDiagnostics.finish(null, DiagnosticOutcome.SUCCESS, completion = AssistantCompletionReason.OUTPUT_LIMIT)
        assertFalse(File(app.noBackupFilesDir, "diagnostics/events-v1.bin").exists())
        DebugDiagnostics.setEnabled(app, true)
        assertNull(DebugDiagnostics.beginLocal(app, false))
        val retired = requireNotNull(DebugDiagnostics.beginLocal(app, true))
        DebugDiagnostics.beginPrivate(app).close()
        DebugDiagnostics.finish(retired, DiagnosticOutcome.SUCCESS, 10, 2, AssistantCompletionReason.OUTPUT_LIMIT)
        assertEquals(0, DebugDiagnostics.status.value.events)
        assertFalse(DebugDiagnostics.preview(app, "")!!.text.contains("event=INFERENCE_FINISH_"))
    }
}
