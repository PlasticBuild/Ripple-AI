package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.net.Uri
import android.speech.tts.TextToSpeech
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantSafetyTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val fileName = "capture-12345678-1234-1234-1234-123456789abc.jpg"
    private fun uri(path: String = "assistant_camera/$fileName") = Uri.parse("content://${app.packageName}.fileprovider/$path")

    @Test fun lateScreenshotAndOldCloseCannotReplaceANewInvocation() {
        val old = AssistantLaunchCapture.begin()
        val current = AssistantLaunchCapture.begin()
        assertFalse(AssistantLaunchCapture.deliver(app, old, null))
        AssistantLaunchCapture.completeWithoutScreenshot(old)
        AssistantLaunchCapture.close(old)
        assertEquals(current, AssistantLaunchCapture.state.value.requestId)
        assertFalse(AssistantLaunchCapture.state.value.received)
        assertTrue(AssistantLaunchCapture.deliver(app, current, null))
        assertTrue(AssistantLaunchCapture.state.value.received)
        assertFalse(AssistantLaunchCapture.deliver(app, current, null))
        AssistantLaunchCapture.close(current)
        assertFalse(AssistantLaunchCapture.accepts(current))
    }

    @Test fun timedOutCaptureRejectsALateImageAndRecycledImageIsIgnored() {
        val first = AssistantLaunchCapture.begin()
        AssistantLaunchCapture.completeWithoutScreenshot(first)
        assertFalse(AssistantLaunchCapture.deliver(app, first, null))
        val second = AssistantLaunchCapture.begin()
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { recycle() }
        assertTrue(AssistantLaunchCapture.deliver(app, second, bitmap))
        assertNull(AssistantLaunchCapture.state.value.screenshot)
        AssistantLaunchCapture.close(second)
    }

    @Test fun launchCaptureStaysInMemoryEvenWhenSnapshotHistoryAndAnalysisAreEnabled() {
        app.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean("snapshot_history_enabled", true).putBoolean("snapshot_analysis_enabled", true).commit()
        val scheduler = app.getSystemService(android.app.job.JobScheduler::class.java)
        scheduler.cancelAll()
        val before = File(app.noBackupFilesDir, "snapshots").listFiles().orEmpty().map { it.name }.toSet()
        val bitmap = Bitmap.createBitmap(20, 30, Bitmap.Config.ARGB_8888)
        val request = AssistantLaunchCapture.begin()
        try {
            assertTrue(AssistantLaunchCapture.deliver(app, request, bitmap))
            assertSame(bitmap, AssistantLaunchCapture.state.value.screenshot)
            assertFalse(bitmap.isRecycled)
            // An automatic record registers cleanup/analysis before its asynchronous disk write.
            assertTrue(scheduler.allPendingJobs.isEmpty())
            assertEquals(before, File(app.noBackupFilesDir, "snapshots").listFiles().orEmpty().map { it.name }.toSet())
        } finally { AssistantLaunchCapture.close(request); bitmap.recycle() }
    }

    @Test fun cameraUrisCannotReadOtherCacheFilesOrExternalProviders() {
        assertEquals(File(app.cacheDir, "assistant-camera/$fileName").canonicalFile, AssistantCamera.ownFile(app, uri()))
        listOf(
            uri("my_cache/private.json"), uri("assistant_camera/../../private.json"),
            uri("assistant_camera/%2e%2e%2fprivate.json"), uri("assistant_camera/not-a-capture.jpg"),
            Uri.parse("content://other.provider/assistant_camera/$fileName"),
            Uri.parse("file:///assistant_camera/$fileName"), uri().buildUpon().query("download=1").build(),
            uri().buildUpon().fragment("other").build()
        ).forEach { assertNull(it.toString(), AssistantCamera.ownFile(app, it)) }
    }

    @Test fun cameraRestoreRequiresAnExistingOwnedFileAndDeletionStaysWithinCameraCache() {
        val file = File(app.cacheDir, "assistant-camera/$fileName")
        file.parentFile!!.mkdirs()
        file.writeText("pending")
        val unrelated = File(app.cacheDir, "keep-this.txt").apply { writeText("keep") }
        try {
            assertEquals(uri(), AssistantCamera.restore(app, uri().toString()))
            AssistantCamera.delete(app, uri("my_cache/keep-this.txt"))
            assertTrue(unrelated.exists())
            AssistantCamera.delete(app, uri())
            assertFalse(file.exists())
            assertNull(AssistantCamera.restore(app, uri().toString()))
        } finally { file.delete(); unrelated.delete() }
    }

    @Test fun emptyCameraOutputFailsBeforeDecoding() = runBlocking {
        val file = File(app.cacheDir, "assistant-camera/$fileName")
        file.parentFile!!.mkdirs(); file.writeBytes(byteArrayOf())
        try {
            try { AssistantCamera.read(app, uri()); fail("Empty output must be rejected") }
            catch (expected: IOException) { assertTrue(expected.message!!.contains("usable photo")) }
        } finally { file.delete() }
    }

    @Test fun readAloudNeverSelectsNetworkOrNotInstalledVoices() {
        assertTrue(AssistantSpeech.offlineVoice(false, emptySet()))
        assertFalse(AssistantSpeech.offlineVoice(true, emptySet()))
        assertFalse(AssistantSpeech.offlineVoice(false, setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)))
    }

    @Test fun readAloudUsesReadableContentAndBoundsTheUtterance() {
        val spoken = AssistantSpeech.spokenText("## **Result** [source](https://example.com) ```secret code``` https://example.org")
        assertTrue(spoken.contains("Result source"))
        assertTrue(spoken.contains("Code block."))
        assertFalse(spoken.contains("secret code")); assertFalse(spoken.contains("https://"))
        assertEquals(4000, AssistantSpeech.spokenText("x".repeat(10000)).length)
    }
}
