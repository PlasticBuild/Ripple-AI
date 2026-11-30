package com.plasticbuild.ripple.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.R
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.LocalInterfaceAnimations

/** Actual indicator pixels/clock; no scanner, capture, lifecycle simulation or preference writes. */
@RunWith(AndroidJUnit4::class)
class QrIndicatorMotionInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun reducedMotionIsStaticAndPreservesIndeterminateStatusAcrossLiveToggle() {
        val motion = mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalInterfaceAnimations provides motion.value) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    Box(Modifier.size(220.dp, 160.dp).background(MaterialTheme.colorScheme.surface)
                        .testTag("qr-indicator"), contentAlignment = Alignment.Center) {
                        ScanningIndicator()
                    }
                }
            }
        }
        fun statusRemainsAccessible() {
            val progress = SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo.Indeterminate)
            compose.onNode(progress).assertIsDisplayed()
            val context = ApplicationProvider.getApplicationContext<Context>()
            compose.onNodeWithText(context.getString(R.string.qr_scanning)).assertIsDisplayed()
        }
        fun pixels(): IntArray {
            val bitmap = compose.onNodeWithTag("qr-indicator").captureToImage().toPixelMap()
            return IntArray(bitmap.width * bitmap.height) { i -> bitmap[i % bitmap.width, i / bitmap.width].toArgb() }
        }
        try {
            compose.mainClock.advanceTimeBy(32)
            statusRemainsAccessible()
            val disabled = pixels()
            compose.mainClock.advanceTimeBy(640)
            assertArrayEquals("Reduced-motion loading must stay visually static", disabled, pixels())

            compose.runOnUiThread { motion.value = true }
            compose.mainClock.advanceTimeBy(64)
            statusRemainsAccessible()
            val moving = pixels()
            compose.mainClock.advanceTimeBy(480)
            assertFalse("Positive control: enabled indicator must animate", moving.contentEquals(pixels()))

            compose.runOnUiThread { motion.value = false }
            compose.mainClock.advanceTimeBy(32)
            statusRemainsAccessible()
            val stopped = pixels()
            compose.mainClock.advanceTimeBy(640)
            assertArrayEquals("Live permission removal must stop indicator motion", stopped, pixels())
            assertArrayEquals("Static status does not depend on the last animated phase", disabled, stopped)
        } finally {
            compose.runOnUiThread { motion.value = false }
            compose.mainClock.autoAdvance = true
        }
    }
}
