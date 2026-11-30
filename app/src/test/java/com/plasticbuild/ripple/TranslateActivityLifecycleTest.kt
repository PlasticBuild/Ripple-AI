package com.plasticbuild.ripple

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Looper
import android.view.WindowManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TranslateActivityLifecycleTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val image = Bitmap.createBitmap(500, 240, Bitmap.Config.ARGB_8888)
    private var controller: ActivityController<TranslateActivity>? = null
    private var session: ScreenTranslator.Session? = null

    @Before fun reset() {
        ScreenTranslator.releasePrepared()
        ScreenTranslator.pending = null
        ScreenTranslator.activeSession(null)
    }

    @After fun close() {
        controller?.pause()?.stop()?.destroy()
        session?.close()
        session?.worker?.join(1000)
        ScreenTranslator.releasePrepared()
        ScreenTranslator.pending = null
        ScreenTranslator.activeSession(null)
        shadowOf(Looper.getMainLooper()).idle()
        image.recycle()
    }

    private fun open(prepared: Boolean = false): ScreenTranslator.Session {
        val value = ScreenTranslator.Session(app, image, Runnable {})
        session = value
        if (prepared) ScreenTranslator.prepared = value
        ScreenTranslator.pendingSession = value
        controller = Robolectric.buildActivity(TranslateActivity::class.java).setup()
        assertSame(value, controller!!.get().session)
        return value
    }

    @Test fun unfoldingIsHandledWithoutDestroyingTheTranslationActivity() {
        val info = app.packageManager.getActivityInfo(ComponentName(app, TranslateActivity::class.java), 0)
        val needed = ActivityInfo.CONFIG_ORIENTATION or ActivityInfo.CONFIG_SCREEN_SIZE or
            ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE or ActivityInfo.CONFIG_SCREEN_LAYOUT
        assertEquals(needed, info.configChanges and needed)
    }

    @Test fun recreatedTranslationWindowOwnsBraveHostSeparatelyFromTheRetainedSession() {
        val processing = ScreenProcessing(app, image, local = { emptyList() }, warm = { _, _ -> }, allowOnline = false)
        processing.start()
        try {
            val retained = open()
            val old = controller!!.get()
            assertSame(old, processing.braveWebsite.hostOwner)
            assertNotSame(retained, processing.braveWebsite.hostOwner)
            controller!!.recreate()
            val replacement = controller!!.get()
            assertSame(retained, replacement.session)
            assertSame(replacement, processing.braveWebsite.hostOwner)
            processing.braveWebsite.releaseHost(old)
            assertSame("A late old window cannot release the replacement", replacement, processing.braveWebsite.hostOwner)
        } finally { processing.close() }
    }

    @Test fun recreationKeepsThePendingWorkerAndScreenshotUntilFinalClose() {
        val value = open()
        val started = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val worker = Thread {
            started.countDown()
            try { CountDownLatch(1).await() }
            catch (_: InterruptedException) { }
            finally { stopped.countDown() }
        }
        value.busy = true
        value.worker = worker
        worker.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))
        val old = controller!!.get()

        controller!!.recreate()
        val replacement = controller!!.get()
        assertNotSame(old, replacement)
        assertSame(value, replacement.session)
        assertSame(worker, value.worker)
        assertTrue(worker.isAlive)
        assertFalse(value.closed)
        assertFalse(replacement.isFinishing)
        assertSame(image, value.bitmap)
        assertFalse(image.isRecycled)
        assertTrue(value.hostedBy(replacement))

        replacement.finish()
        controller!!.pause().stop().destroy()
        controller = null
        assertTrue(value.closed)
        assertTrue(stopped.await(1, TimeUnit.SECONDS))
        assertFalse(image.isRecycled)
        assertSame(app, value.hostContext.baseContext)
    }

    @Test fun recreationKeepsLanguagesCompletedResultsSelectionAndFindQuery() {
        val value = open()
        value.sourceLanguage = "tr"
        value.targetLanguage = "en"
        value.input.text = "Input: Turkish"
        val original = ScreenTranslator.Region(Rect(10, 30, 410, 70), "sakalı test etmek")
        val translated = ScreenTranslator.Region(original).apply { this.translated = "testing the beard" }
        assertTrue(ScreenTranslator.prepareRegion(image, translated, ScreenTranslator.RegionScratch()))
        value.localOriginals = listOf(original)
        value.localResults = listOf(translated)
        value.displayProcessing()
        value.canvas.snapshot()
        value.canvas.start = 0
        value.canvas.end = 7
        value.findField.setText("beard")

        controller!!.recreate()
        assertSame(value, controller!!.get().session)
        assertEquals("tr", value.sourceLanguage)
        assertEquals("en", value.targetLanguage)
        assertEquals("Input: Turkish", value.input.text.toString())
        assertSame(translated, value.canvas.regions.single())
        assertEquals(0, value.canvas.start)
        assertEquals(7, value.canvas.end)
        assertEquals("beard", value.canvas.findQuery)
        assertFalse(value.canvas.findMatches.isEmpty())
        assertNull(value.worker)
    }

    @Test fun recreatedLanguagePickerUsesNewActivityAndOldPickerIsDismissed() {
        val value = open()
        value.input.performClick()
        val oldPicker = value.languagePicker
        assertNotNull(oldPicker)
        assertTrue(oldPicker.isShowing)

        controller!!.recreate()
        val replacement = controller!!.get()
        assertFalse(oldPicker.isShowing)
        assertNull(value.languagePicker)
        value.input.performClick()
        val newPicker = value.languagePicker
        assertTrue(newPicker.isShowing)
        assertTrue(hasContext(newPicker.context, replacement))
        assertNotEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, newPicker.window!!.attributes.type)
        value.closeButton.performClick()
        assertTrue(replacement.isFinishing)
    }

    @Test fun releasingCaptureWhileActivityIsRecreatingCannotReviveClosedSession() {
        val value = open(prepared = true)
        ScreenTranslator.releasePrepared()
        assertTrue(value.closed)
        assertFalse(image.isRecycled)
        controller!!.recreate()
        assertTrue(controller!!.get().isFinishing)
        assertNull(controller!!.get().session)
    }

    @Test fun detachingAnOldHostDoesNotDisconnectReplacementControls() {
        val value = open()
        val old = controller!!.get()
        controller!!.recreate()
        val replacement = controller!!.get()
        value.detachHost(old)
        assertTrue(value.hostedBy(replacement))
        assertNotNull(value.root.parent)
        value.closeButton.performClick()
        assertTrue(replacement.isFinishing)
    }

    @Test fun closingPreparedTranslationKeepsCaptureCacheUntilCaptureIsReleased() {
        val value = open(prepared = true)
        controller!!.get().finish()
        controller!!.pause().stop().destroy()
        controller = null
        assertFalse(value.closed)
        assertSame(value, ScreenTranslator.prepared)
        assertSame(app, value.hostContext.baseContext)
        assertFalse(image.isRecycled)
        ScreenTranslator.releasePrepared()
        assertTrue(value.closed)
        assertNull(ScreenTranslator.prepared)
        assertFalse(image.isRecycled)
    }

    private fun hasContext(context: Context, wanted: Context): Boolean {
        var current = context
        while (current is ContextWrapper) {
            if (current === wanted) return true
            val next = current.baseContext
            if (next === current) return false
            current = next
        }
        return current === wanted
    }
}
