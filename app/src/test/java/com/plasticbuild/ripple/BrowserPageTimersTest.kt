package com.plasticbuild.ripple

import android.webkit.WebView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class BrowserPageTimersTest {
    private class Page : WebView(RuntimeEnvironment.getApplication()) {
        var timerPauses = 0
        var timerResumes = 0
        override fun pauseTimers() { timerPauses++ }
        override fun resumeTimers() { timerResumes++ }
    }

    @Test fun pausingOrDisposingOneWindowCannotSuspendTheOtherActiveWindow() {
        val first = Page(); val second = Page()
        try {
            BrowserPageTimers.setRunning(first, true)
            BrowserPageTimers.setRunning(second, true)
            BrowserPageTimers.setRunning(first, false)
            assertEquals(0, first.timerPauses)
            BrowserPageTimers.release(first)
            assertEquals(0, first.timerPauses)
            BrowserPageTimers.setRunning(second, false)
            assertEquals(1, second.timerPauses)
            BrowserPageTimers.setRunning(second, true)
            assertEquals(2, second.timerResumes)
        } finally {
            BrowserPageTimers.release(first); BrowserPageTimers.release(second)
            first.destroy(); second.destroy()
        }
    }
}
