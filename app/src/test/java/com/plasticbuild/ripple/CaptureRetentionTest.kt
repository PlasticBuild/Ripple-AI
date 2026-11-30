package com.plasticbuild.ripple

import android.app.job.JobScheduler
import android.graphics.Bitmap
import com.plasticbuild.ripple.data.BitmapRepository
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CaptureRetentionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val images = mutableListOf<Bitmap>()
    private fun image() = Bitmap.createBitmap(20, 30, Bitmap.Config.ARGB_8888).also(images::add)
    @Before fun setup() {
        BitmapRepository.clear()
        app.getSharedPreferences("circle_custom", 0).edit().clear()
            .putBoolean("snapshot_history_enabled", true).putBoolean("snapshot_analysis_enabled", true).commit()
        app.getSystemService(JobScheduler::class.java).cancelAll()
    }
    @After fun cleanup() { BitmapRepository.clear(); images.forEach(Bitmap::recycle) }

    @Test fun laterGhostChoiceCannotFollowAnAutomaticCaptureSaveOrBeUndoneByTurningItOff() {
        val before = File(app.noBackupFilesDir, "snapshots").listFiles().orEmpty().map { it.name }.toSet()
        val capture = image()
        BitmapRepository.setScreenshot(capture, app)
        assertEquals(false, BitmapRepository.captureGhost(capture))
        assertTrue(app.getSystemService(JobScheduler::class.java).allPendingJobs.isEmpty())
        BitmapRepository.setGhost(capture, true)
        BitmapRepository.setGhost(capture, false)
        BitmapRepository.finishCapture(capture)
        assertTrue(app.getSystemService(JobScheduler::class.java).allPendingJobs.isEmpty())
        assertEquals(before, File(app.noBackupFilesDir, "snapshots").listFiles().orEmpty().map { it.name }.toSet())
        assertFalse(capture.isRecycled)
    }

    @Test fun importedImagesLeavePrivacyUnselectedSoDeveloperDefaultStillApplies() {
        GhostPreferences.setKeepOn(app, true)
        val capture = image()
        BitmapRepository.setScreenshot(capture)
        assertNull(BitmapRepository.captureGhost(capture))
        assertTrue(BitmapRepository.captureGhost(capture) ?: GhostPreferences.keepOn(app))
        BitmapRepository.setGhost(capture, true)
        BitmapRepository.finishCapture(capture)
        assertTrue(app.getSystemService(JobScheduler::class.java).allPendingJobs.isEmpty())
    }

    @Test fun retiredCaptureCallbacksCannotChangeOrCommitItsReplacement() {
        val old = image(); val current = image()
        BitmapRepository.setScreenshot(old, app)
        BitmapRepository.makePrivate(old)
        BitmapRepository.setScreenshot(current, app)
        BitmapRepository.setGhost(old, true)
        BitmapRepository.finishCapture(old)
        assertSame(current, BitmapRepository.getScreenshot())
        assertEquals(false, BitmapRepository.captureGhost(current))
        assertEquals(0L, BitmapRepository.getCaptureStartedAt(old))
        assertTrue(app.getSystemService(JobScheduler::class.java).allPendingJobs.isEmpty())
    }
}
