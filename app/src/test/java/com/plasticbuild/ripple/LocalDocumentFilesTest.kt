package com.plasticbuild.ripple

import android.os.Looper
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
class LocalDocumentFilesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun <T> onMain(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val job = SupervisorJob(); val task = CoroutineScope(job + Dispatchers.Main.immediate).async(block = block)
        try { withTimeout(30_000) {
            while (!task.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(10) }
            task.await()
        } } finally { job.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    private fun attachment(name: String = "Result.docx") = LumoAttachment(name,
        document = LumoDocument.fromBytes("SYNTHETIC_PRIVATE_DOCUMENT".toByteArray(), "application/vnd.openxmlformats-officedocument.wordprocessingml.document"))

    @Test fun ghostExportsAreDiscardedOnCloseAndLateExportsCannotSurvive(): Unit = onMain {
        val ghost = LumoConversation(app, null, null, homeChat = true, ghost = true)
        val ordinary = LumoConversation(app, null, null, homeChat = true)
        val original = attachment()
        val exported = LocalDocumentFiles.prepareExport(app, original, ghost)
        val retained = LocalDocumentFiles.prepareExport(app, original, ordinary)
        try {
            assertArrayEquals(original.document!!.bytes, exported.readBytes())
            ghost.close(); assertFalse(exported.exists()); assertTrue(retained.exists())
            assertThrows(IOException::class.java) { LocalDocumentFiles.prepareExport(app, original, ghost) }
            assertFalse(exported.parentFile!!.listFiles().orEmpty().any { it.name.startsWith("ghost-") })
        } finally { ghost.close(); ordinary.close(); exported.delete(); retained.delete() }
    }

    @Test fun startupCleanupOnlyDeletesOwnedPreviousGhostFiles(): Unit = onMain {
        val ghost = LumoConversation(app, null, null, homeChat = true, ghost = true)
        val active = LocalDocumentFiles.prepareExport(app, attachment(), ghost)
        val old = File(active.parentFile, "ghost-${UUID.randomUUID()}-${UUID.randomUUID()}.docx").apply { writeText("old private data") }
        val unrelated = File(active.parentFile, "ghost-unrelated.docx").apply { writeText("keep") }
        try {
            LocalPdfFiles.cleanupTransient(app)
            assertFalse(old.exists()); assertTrue(active.exists()); assertTrue(unrelated.exists())
        } finally { ghost.close(); active.delete(); old.delete(); unrelated.delete() }
    }

    @Test fun untrustedDisplayNameCannotEscapeOwnedExportDirectory() {
        val source = attachment("../../../../private/Document.DOCX")
        val file = LocalDocumentFiles.prepareExport(app, source)
        try {
            assertEquals(File(app.cacheDir, "document-edits").canonicalFile, file.parentFile!!.canonicalFile)
            assertTrue(file.name.matches(Regex("[a-f0-9-]{36}\\.docx")))
            assertArrayEquals(source.document!!.bytes, file.readBytes())
        } finally { file.delete() }
    }

    @Test fun closedOrdinaryOwnerCannotCreateAnOrphanedExport(): Unit = onMain {
        val owner = LumoConversation(app, null, null, homeChat = true)
        owner.close()
        assertThrows(IOException::class.java) { LocalDocumentFiles.prepareExport(app, attachment(), owner) }
    }
}
