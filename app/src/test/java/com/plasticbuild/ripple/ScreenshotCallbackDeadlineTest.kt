package com.plasticbuild.ripple

import android.os.Handler
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScreenshotCallbackDeadlineTest {
    @Test fun missingCallbackReleasesRequestOnce() {
        var expired = 0
        val deadline = ScreenshotCallbackDeadline(Handler(Looper.getMainLooper()))
        deadline.start(1) { expired++ }
        shadowOf(Looper.getMainLooper()).idleFor(2_999, TimeUnit.MILLISECONDS)
        assertEquals(0, expired)
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MILLISECONDS)
        assertEquals(1, expired)
        shadowOf(Looper.getMainLooper()).idleFor(4_000, TimeUnit.MILLISECONDS)
        assertEquals(1, expired)
    }

    @Test fun successAndCancellationRemoveTimeout() {
        var expired = 0
        val deadline = ScreenshotCallbackDeadline(Handler(Looper.getMainLooper()))
        deadline.start(1) { expired++ }; deadline.complete(1)
        shadowOf(Looper.getMainLooper()).idleFor(4_000, TimeUnit.MILLISECONDS)
        deadline.start(2) { expired++ }; deadline.cancel()
        shadowOf(Looper.getMainLooper()).idleFor(4_000, TimeUnit.MILLISECONDS)
        assertEquals(0, expired)
    }

    @Test fun lateCompletionCannotCancelNewRequest() {
        val expired = mutableListOf<Long>()
        val deadline = ScreenshotCallbackDeadline(Handler(Looper.getMainLooper()))
        deadline.start(1) { expired.add(1) }
        deadline.start(2) { expired.add(2) }
        deadline.complete(1)
        shadowOf(Looper.getMainLooper()).idleFor(3_000, TimeUnit.MILLISECONDS)
        assertEquals(listOf(2L), expired)
    }
}
