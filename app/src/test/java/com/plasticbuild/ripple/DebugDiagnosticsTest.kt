package com.plasticbuild.ripple

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitAll

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DebugDiagnosticsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val journalFile get() = File(app.noBackupFilesDir, "diagnostics/events-v1.bin")
    private val reportFile get() = File(app.cacheDir, "diagnostics/report.txt")
    @Before fun setup() {
        DebugDiagnostics.resetMemoryForTest()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        journalFile.delete(); reportFile.delete()
    }
    @After fun cleanup() { DebugDiagnostics.setEnabled(app, false); DebugDiagnostics.awaitDiskForTest(); DebugDiagnostics.resetMemoryForTest() }
    @Test fun featureDefaultsOffAndDoesNotWritePreferencesOrEvents() {
        DebugDiagnostics.record(app, DiagnosticEvent.APP_START); DebugDiagnostics.awaitDiskForTest()
        assertFalse(DebugDiagnostics.status.value.enabled)
        assertEquals(0, DebugDiagnostics.status.value.events)
        assertTrue(app.getSharedPreferences("circle_custom", 0).all.isEmpty())
        assertFalse(journalFile.exists()); assertNull(DebugDiagnostics.preview(app, ""))
    }
    @Test fun savedTypedEventsSurviveRestartAndStopPreservesReport() {
        DebugDiagnostics.setEnabled(app, true); DebugDiagnostics.record(app, DiagnosticEvent.APP_START)
        DebugDiagnostics.setRecording(app, false); DebugDiagnostics.awaitDiskForTest()
        assertTrue(journalFile.isFile && journalFile.length() <= DiagnosticJournal.MAX_STORED_BYTES)
        DebugDiagnostics.resetMemoryForTest(); DebugDiagnostics.initialize(app)
        assertFalse(DebugDiagnostics.status.value.recording)
        assertTrue(DebugDiagnostics.preview(app, "")!!.text.contains("event=APP_START"))
    }
    @Test fun ghostLeaseBlocksRecordingAndExportUntilEveryOwnerCloses() {
        DebugDiagnostics.setEnabled(app, true)
        val first = DebugDiagnostics.beginPrivate(app); val second = DebugDiagnostics.beginPrivate(app)
        DebugDiagnostics.record(app, DiagnosticEvent.CTS_CONNECTED); DebugDiagnostics.awaitDiskForTest()
        assertEquals(0, DebugDiagnostics.status.value.events)
        assertNull(DebugDiagnostics.preview(app, "must not export")); assertFalse(journalFile.exists())
        first.close(); first.close()
        assertTrue(DebugDiagnostics.status.value.privateBlocked)
        second.close(); assertFalse(DebugDiagnostics.status.value.privateBlocked)
        DebugDiagnostics.record(app, DiagnosticEvent.APP_START)
        assertEquals(1, DebugDiagnostics.status.value.events)
    }
    @Test fun unknownInferenceCannotLogAndClearDisableDeleteOnlyOwnedDiagnosticFiles() {
        DebugDiagnostics.setEnabled(app, true)
        assertNull(DebugDiagnostics.beginLocal(app, false))
        val sibling = File(app.noBackupFilesDir, "unrelated-synthetic.txt").apply { writeText("keep") }
        reportFile.parentFile!!.mkdirs(); reportFile.writeText("synthetic explicit export")
        DebugDiagnostics.clear(app); DebugDiagnostics.awaitDiskForTest()
        assertFalse(journalFile.exists()); assertFalse(reportFile.exists()); assertEquals("keep", sibling.readText())
        DebugDiagnostics.record(app, DiagnosticEvent.APP_START); DebugDiagnostics.awaitDiskForTest()
        assertTrue(journalFile.exists())
        DebugDiagnostics.setEnabled(app, false); DebugDiagnostics.awaitDiskForTest()
        assertFalse(journalFile.exists()); assertFalse(reportFile.exists()); assertEquals("keep", sibling.readText())
        sibling.delete()
    }
    @Test fun publicRequestUsesClosedModelBackendAndNumericDuration() {
        DebugDiagnostics.setEnabled(app, true)
        val ticket = DebugDiagnostics.beginLocal(app, true)
        assertNotNull(ticket)
        DebugDiagnostics.dispatch(ticket, RustInferenceWorkerProfile.FAST, RustInferenceWorkerBackend.VULKAN)
        DebugDiagnostics.finish(ticket, DiagnosticOutcome.SUCCESS)
        val report = DebugDiagnostics.preview(app, "")!!.text
        assertTrue(report.contains("event=INFERENCE_DISPATCH result=NONE model=FAST requestedBackend=VULKAN"))
        assertTrue(report.contains("event=INFERENCE_END result=SUCCESS"))
        assertTrue(report.contains("durationMs=0") || Regex("durationMs=[1-9][0-9]*").containsMatchIn(report))
    }
    @Test fun privacyAndStopInvalidateOlderRequestCompletion() {
        DebugDiagnostics.setEnabled(app, true)
        val beforePrivate = DebugDiagnostics.beginLocal(app, true)
        val privateLease = DebugDiagnostics.beginPrivate(app)
        privateLease.close()
        DebugDiagnostics.finish(beforePrivate, DiagnosticOutcome.SUCCESS)
        assertEquals(0, DebugDiagnostics.status.value.events)
        val beforeStop = DebugDiagnostics.beginLocal(app, true)
        DebugDiagnostics.setRecording(app, false); DebugDiagnostics.setRecording(app, true)
        DebugDiagnostics.finish(beforeStop, DiagnosticOutcome.SUCCESS)
        assertFalse(DebugDiagnostics.preview(app, "")!!.text.contains("event=INFERENCE_END"))
    }
    @Test fun replacementExportUsesNewFileAndInvalidatesPriorOwnership() = runBlocking {
        DebugDiagnostics.setEnabled(app, true); DebugDiagnostics.awaitDiskForTest()
        val first = DebugDiagnostics.prepareExport(app, DebugDiagnostics.preview(app, "first synthetic note")!!)!!
        assertTrue(DebugDiagnostics.isCurrentExport(first))
        val oldHandle = java.nio.file.Files.newInputStream(first.file.toPath())
        val second = DebugDiagnostics.prepareExport(app, DebugDiagnostics.preview(app, "second synthetic note")!!)!!
        assertNotEquals(first.file, second.file)
        assertFalse(DebugDiagnostics.isCurrentExport(first)); assertFalse(first.file.exists())
        assertTrue(DebugDiagnostics.isCurrentExport(second))
        assertFalse(oldHandle.bufferedReader().use { it.readText() }.contains("second synthetic note"))
        assertTrue(second.file.readText().contains("second synthetic note"))
        DebugDiagnostics.beginPrivate(app).use {
            assertFalse(DebugDiagnostics.isCurrentExport(second))
            assertNull(DebugDiagnostics.prepareExport(app, DebugDiagnostics.Preview(second.epoch, "stale synthetic")))
        }
        DebugDiagnostics.awaitDiskForTest(); assertFalse(second.file.exists())
    }
    @Test fun concurrentExportsHaveOneCurrentFileWithTheMatchingPreview() = runBlocking {
        DebugDiagnostics.setEnabled(app, true); DebugDiagnostics.awaitDiskForTest()
        val descriptions = listOf("concurrent synthetic A", "concurrent synthetic B")
        val exports = descriptions.map { description ->
            async(Dispatchers.Default) {
                val preview = DebugDiagnostics.preview(app, description)!!
                DebugDiagnostics.prepareExport(app, preview)?.let { it to preview.text }
            }
        }.awaitAll().filterNotNull()
        val current = exports.filter { DebugDiagnostics.isCurrentExport(it.first) }
        assertEquals(1, current.size)
        assertEquals(current.single().second, current.single().first.file.readText())
        assertEquals(1, File(app.cacheDir, "diagnostics").listFiles()!!.count { it.name.startsWith("report-") })
    }
    @Test fun staleJournalCleanupCannotDeleteAnExportFromANewerEpoch() = runBlocking {
        DebugDiagnostics.setEnabled(app, true); DebugDiagnostics.awaitDiskForTest()
        val oldEpoch = DebugDiagnostics.preview(app, "")!!.epoch
        DebugDiagnostics.setRecording(app, false); DebugDiagnostics.setRecording(app, true)
        DebugDiagnostics.awaitDiskForTest()
        val fresh = DebugDiagnostics.prepareExport(app, DebugDiagnostics.preview(app, "new epoch")!!)!!
        DebugDiagnostics.retireExportsThrough(app, oldEpoch)
        assertTrue(DebugDiagnostics.isCurrentExport(fresh)); assertTrue(fresh.file.isFile)
        assertTrue(fresh.file.readText().contains("new epoch"))
    }
    @Test fun lastPrivateOwnerCreatesANewEpochBeforePublicExport() = runBlocking {
        DebugDiagnostics.setEnabled(app, true); DebugDiagnostics.awaitDiskForTest()
        val priorEpoch = DebugDiagnostics.preview(app, "")!!.epoch
        val lease = DebugDiagnostics.beginPrivate(app)
        val retiredPrivateEpoch = priorEpoch + 1
        lease.close(); DebugDiagnostics.record(app, DiagnosticEvent.APP_START)
        val publicPreview = DebugDiagnostics.preview(app, "public again")!!
        assertTrue(publicPreview.epoch > retiredPrivateEpoch)
        val fresh = DebugDiagnostics.prepareExport(app, publicPreview)!!
        DebugDiagnostics.retireExportsThrough(app, retiredPrivateEpoch)
        assertTrue(DebugDiagnostics.isCurrentExport(fresh)); assertTrue(fresh.file.isFile)
    }
}
