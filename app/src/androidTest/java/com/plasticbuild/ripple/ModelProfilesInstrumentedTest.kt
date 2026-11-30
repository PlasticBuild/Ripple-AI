package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ModelProfilesInstrumentedTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val app = instrument.targetContext

    @Test fun everyDetectorUsesItsRealNativeModelAndReleasesResources() = runBlocking {
        val previous = ObjectDetectionSettings.profile(app)
        val enabled = ObjectDetectionSettings.enabled(app)
        val photo = instrument.context.assets.open("object_detection_benchmark/chelsea.png").use(BitmapFactory::decodeStream)!!
        try {
            ObjectDetectionSettings.setEnabled(app, true)
            for (profile in ObjectDetectionSettings.Profile.entries) {
                ObjectDetectionSettings.setProfile(app, profile)
                val result = LocalObjectDetector.detect(app, photo)
                assertTrue("${profile.title} must detect the fixture cat", result.boxes.any { it.label == "cat" })
                assertTrue(result.boxes.all { it.left >= 0 && it.top >= 0 && it.right <= 1 && it.bottom <= 1 && it.right > it.left && it.bottom > it.top })
                assertEquals("Runtime must close after ${profile.title}", 0, LocalObjectDetector.activeSessions)
                assertFalse(photo.isRecycled)
            }
        } finally {
            photo.recycle()
            ObjectDetectionSettings.setProfile(app, previous)
            ObjectDetectionSettings.setEnabled(app, enabled)
        }
    }

    @Test fun everyOcrProfileRecognizesSyntheticTextWithOriginalPhotoCoordinates() {
        val previous = OcrProfiles.selected(app)
        val photo = Bitmap.createBitmap(1000, 300, Bitmap.Config.ARGB_8888)
        Canvas(photo).apply {
            drawColor(Color.WHITE)
            drawText("RIPPLE OFFLINE TEXT", 45f, 150f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 72f })
        }
        try {
            for (profile in listOf(OcrProfiles.AUTO, OcrProfiles.BALANCED, OcrProfiles.QUALITY)) {
                OcrProfiles.select(app, profile)
                val words = requireNotNull(CopyOcr.recognize(app, photo))
                val text = CopyOcr.selectionText(words)
                assertTrue("$profile did not recognize Ripple: $text", text.contains("RIPPLE", ignoreCase = true))
                assertTrue("$profile did not recognize offline: $text", text.contains("OFFLINE", ignoreCase = true))
                assertTrue(words.all { word -> word.bounds().let { it.left >= 0 && it.top >= 0 && it.right <= photo.width && it.bottom <= photo.height && it.width() > 0 && it.height() > 0 } })
                val ripple = words.first { it.text().equals("RIPPLE", ignoreCase = true) }.bounds()
                assertTrue("$profile moved the text away from its drawn origin: $ripple",
                    ripple.left in 35f..70f && ripple.top in 80f..115f && ripple.bottom in 140f..165f && ripple.right in 230f..340f)
            }
        } finally { photo.recycle(); OcrProfiles.select(app, previous) }
    }

    @Test fun qualityReaderActuallyLoadsItsSeparateNativeEnglishAndTurkishModels() {
        val photo = Bitmap.createBitmap(1000, 400, Bitmap.Config.ARGB_8888)
        Canvas(photo).apply {
            drawColor(Color.WHITE)
            val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 70f }
            drawText("RIPPLE OFFLINE TEXT", 45f, 125f, ink)
            drawText("Merhaba dünya", 45f, 260f, ink)
        }
        try {
            // Direct invocation prevents the normal fallback from hiding a broken quality reader.
            val lines = QualityOcr.lines(app, photo)
            val text = lines.joinToString("\n") { it.text }
            assertTrue(text, text.contains("RIPPLE", ignoreCase = true))
            assertTrue(text, text.contains("Merhaba", ignoreCase = true))
            assertTrue(text, text.contains("dünya", ignoreCase = true))
            assertTrue(lines.size >= 2)
            assertTrue(lines.all { it.box.left >= 0 && it.box.top >= 0 && it.box.right <= photo.width && it.box.bottom <= photo.height })
            val first = lines.first { it.text.contains("RIPPLE", ignoreCase = true) }.box
            val second = lines.first { it.text.contains("Merhaba", ignoreCase = true) }.box
            assertTrue("Quality first-line coordinates: $first", first.left in 35..70 && first.top in 50..100 && first.bottom in 110..145)
            assertTrue("Quality second-line coordinates: $second", second.left in 35..70 && second.top in 180..225 && second.bottom in 245..280)
        } finally { photo.recycle() }
    }
}
