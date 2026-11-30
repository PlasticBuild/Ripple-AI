package com.plasticbuild.ripple

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.core.content.FileProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScreenImageShareTest {
    @Test fun recycledCaptureDoesNotLeaveAShareFile() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888); bitmap.recycle()
        val before = java.io.File(app.cacheDir, "screen-share").listFiles().orEmpty().map { it.name }.toSet()
        try { ScreenImageShare.prepare(app, bitmap); fail("Recycled capture must fail") }
        catch (_: java.io.IOException) { }
        assertEquals(before, java.io.File(app.cacheDir, "screen-share").listFiles().orEmpty().map { it.name }.toSet())
    }
}
