package com.plasticbuild.ripple

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

/** FileProvider path and grant checks run on Android, not Windows JVM path rules. */
@RunWith(AndroidJUnit4::class)
class ScreenImageShareInstrumentedTest {
    @Test fun sharesExactPixelsThroughAReadOnlyContentGrant() = runBlocking {
        val app = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val bitmap = Bitmap.createBitmap(7, 9, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE); setPixel(3, 4, Color.RED) }
        val uri = ScreenImageShare.prepare(app, bitmap)
        try {
            assertEquals("content", uri.scheme)
            val restored = app.contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it) }
            assertEquals(7, restored.width); assertEquals(9, restored.height)
            assertEquals(Color.RED, restored.getPixel(3, 4)); restored.recycle()
            val chooser = ScreenImageShare.intent(uri)
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            @Suppress("DEPRECATION") val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
            assertEquals(Intent.ACTION_SEND, send.action); assertEquals("image/png", send.type)
            assertEquals(uri, send.clipData!!.getItemAt(0).uri)
            assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(0, send.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            assertFalse(bitmap.isRecycled)
        } finally { app.contentResolver.delete(uri, null, null); bitmap.recycle() }
    }

}
