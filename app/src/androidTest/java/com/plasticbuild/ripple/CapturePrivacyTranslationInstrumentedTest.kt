package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.data.BitmapRepository
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real capture overlay and OCR on a synthetic screen, without reading a phone screen or saving a snapshot. */
@RunWith(AndroidJUnit4::class)
class CapturePrivacyTranslationInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun ghostKeepsCaptureVisibleAndClosingTranslateRetainsTheSelection() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(BuildConfig.DEBUG && app.packageName in setOf("com.plasticbuild.ripple.app.idleqa", "com.plasticbuild.ripple.app.fix85qa"))
        assertNull(BitmapRepository.getScreenshot())
        val capture = Bitmap.createBitmap(822, 1918, Bitmap.Config.ARGB_8888)
        Canvas(capture).apply {
            drawColor(Color.WHITE)
            val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 40f }
            drawText("The cat is sleeping in the garden.", 56f, 540f, ink)
            drawText("The dog is running down the road.", 56f, 611f, ink)
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            BitmapRepository.setScreenshot(capture)
            BitmapRepository.setGhost(capture, false)
        }
        try {
            ActivityScenario.launch<OverlayActivity>(OverlayNavigation.intent(app)).use {
                compose.waitUntil(12_000) { compose.onAllNodesWithTag("overlay-ghost-toggle").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("overlay-ghost-toggle").performClick()
                compose.waitUntil(7_000) { BitmapRepository.captureGhost(capture) == true }
                compose.waitForIdle()
                // Model the same whole-screen region left by Screen Translate, without storing it.
                compose.runOnIdle { assertTrue(BitmapRepository.acceptTranslation(capture)) }
                compose.onNodeWithText("Copy text").assertIsDisplayed().performClick()
                onView(withText("Translate")).inRoot(isPlatformPopup()).check(matches(isDisplayed())).perform(click())
                onView(withText("English translation")).inRoot(isDialog()).check(matches(isDisplayed()))
                pressBack()
                onView(withText("Translate")).inRoot(isPlatformPopup()).check(matches(isDisplayed()))
            }
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                if (BitmapRepository.getScreenshot() === capture) BitmapRepository.clear()
            }
        }
    }
}
