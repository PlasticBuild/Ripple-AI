package com.plasticbuild.ripple

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HostAtomicFile::class])
class LocalModelPartialDiscardTest {
    private fun field(name: String) = LocalModelManager::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Test fun activeSingleDownloadIsNotCancelledOrRelabelledByStaleDiscard() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val active = field("active")
        val previous = active.get(LocalModelManager)
        val task = Job()
        val status = LocalModelManager.status.value
        val plan = LocalModelManager.downloadPlan.value
        active.set(LocalModelManager, task)
        try {
            try { withTimeout(5_000) { LocalModelManager.discardPartial(app, "quality") }; fail("Busy request accepted") }
            catch (expected: IOException) { assertTrue(expected.message.orEmpty().contains("busy")) }
            assertTrue(task.isActive)
            assertSame(task, active.get(LocalModelManager))
            assertEquals(status, LocalModelManager.status.value)
            assertEquals(plan, LocalModelManager.downloadPlan.value)
        } finally { active.set(LocalModelManager, previous); task.cancel() }
        Unit
    }

    @Test fun newlyStartedAllPackQueueIsNotCancelledOrReset() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val controller = field("downloads").get(LocalModelManager) as LocalModelDownloadController
        val current = LocalModelDownloadController::class.java.getDeclaredField("current").apply { isAccessible = true }
        val previous = current.get(controller)
        val task = Job()
        val status = LocalModelManager.status.value
        val plan = LocalModelManager.downloadPlan.value
        current.set(controller, task)
        try {
            try { withTimeout(5_000) { LocalModelManager.discardPartial(app, "quality") }; fail("Busy queue accepted") }
            catch (expected: IOException) { assertTrue(expected.message.orEmpty().contains("busy")) }
            assertTrue(task.isActive)
            assertSame(task, controller.activeJob())
            assertEquals(status, LocalModelManager.status.value)
            assertEquals(plan, LocalModelManager.downloadPlan.value)
        } finally { current.set(controller, previous); task.cancel() }
        Unit
    }

    @Test fun lockedStorageRejectsInsteadOfWaitingBehindTheOperation() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val mutex = field("mutex").get(LocalModelManager) as Mutex
        val before = LocalModelManager.status.value
        assertTrue(mutex.tryLock())
        try {
            try { withTimeout(5_000) { LocalModelManager.discardPartial(app, "quality") }; fail("Busy storage accepted") }
            catch (expected: IOException) { assertTrue(expected.message.orEmpty().contains("busy")) }
            assertTrue(mutex.isLocked)
            assertEquals(before, LocalModelManager.status.value)
        } finally { mutex.unlock() }
        Unit
    }

    @Test fun permittedPartialCleanupPreservesAnActiveLocalRequestAndSelection() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("circle_custom", 0)
        prefs.edit().putString("local_ai_model_profile", "balanced").apply()
        val profile = LocalModelCatalog.smallestProfile
        val directory = LocalModelManager.storageDirectory(app, profile).apply { mkdirs() }
        val partial = File(directory, profile.files.first().name + ".part")
        assertFalse(partial.exists())
        partial.writeBytes(byteArrayOf(1, 2, 3, 4))
        val began = CompletableDeferred<Unit>()
        // Exercises the real request owner/Stop boundary without loading JNI or a model.
        val request = launch(start = CoroutineStart.UNDISPATCHED) {
            LocalVisionRuntime.userRequest(app) { began.complete(Unit); awaitCancellation() }
        }
        try {
            withTimeout(5_000) { began.await(); LocalModelManager.discardPartial(app, profile.id) }
            assertFalse(partial.exists())
            assertTrue(request.isActive)
            assertFalse(LocalVisionRuntime.paused.value)
            assertEquals("lfm3_vl_2b_q4", LocalModelManager.selectedProfile(app).id) // Saved balanced migrates to its LFM3 successor.
            assertEquals(false, prefs.getBoolean("local_ai_stopped", false))
        } finally { request.cancelAndJoin(); partial.delete() }
        Unit
    }
}
