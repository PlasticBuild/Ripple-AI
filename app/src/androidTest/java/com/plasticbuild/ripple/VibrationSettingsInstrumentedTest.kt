package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.Switch
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Actual native controls with isolated preferences; settings interactions never trigger vibration. */
@RunWith(AndroidJUnit4::class)
class VibrationSettingsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var isolated: Context
    private lateinit var settings: VibrationSettingsView
    private val prefix = "vibration-ui-${UUID.randomUUID()}-"
    private val preferenceNames = mutableSetOf<String>()
    private val visible = mutableStateOf(true)

    @Before fun prepare() {
        val host = compose.activity
        isolated = object : ContextWrapper(host) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(preferenceNames) { preferenceNames += name }
                return host.getSharedPreferences(prefix + name, mode)
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
                if (visible.value) AndroidView(factory = { VibrationSettingsView(isolated).also { settings = it } },
                    modifier = Modifier.fillMaxSize())
            } }
        }
        compose.waitForIdle()
    }

    @After fun cleanup() {
        compose.runOnUiThread { visible.value = false }
        compose.waitForIdle()
        synchronized(preferenceNames) { preferenceNames.toList() }.forEach {
            compose.activity.deleteSharedPreferences(prefix + it)
        }
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    @Test fun threeDirectControlsAreVisibleWithIndependentTogglesAndThemeColors() {
        compose.runOnIdle {
            val controls = descendants(settings)
            val toggles = controls.filterIsInstance<Switch>()
            val sliders = controls.filterIsInstance<SeekBar>()
            assertEquals(listOf("Activation", "Toolbar taps", "While drawing"), toggles.map { it.text.toString() })
            assertEquals(3, sliders.size)
            toggles.forEach {
                assertTrue(it.isShown)
                assertTrue(it.isChecked)
                assertFalse(it.isHapticFeedbackEnabled)
                assertEquals(ThemeSupport.text(isolated), it.currentTextColor)
                assertEquals(ThemeSupport.accent(isolated), it.thumbTintList!!.getColorForState(intArrayOf(android.R.attr.state_checked), 0))
            }
            sliders.forEach { assertTrue(it.isShown); assertTrue(it.isEnabled); assertEquals(100, it.progress) }
            toggles[1].performClick()
            assertFalse(FeedbackHaptics.toolbarEnabled(isolated))
            assertFalse(sliders[1].isEnabled)
            assertTrue(FeedbackHaptics.activationEnabled(isolated))
            assertTrue(FeedbackHaptics.drawingEnabled(isolated))
            assertTrue(sliders[0].isEnabled)
            assertTrue(sliders[2].isEnabled)
        }
    }

    @Test fun touchingOneIntensitySliderPersistsOnlyThatEventAndRefreshRetainsIt() {
        compose.runOnIdle {
            val slider = descendants(settings).filterIsInstance<SeekBar>()
                .single { it.contentDescription == "Activation vibration intensity" }
            assertTrue(slider.width > slider.paddingLeft + slider.paddingRight)
            val x = slider.paddingLeft + (slider.width - slider.paddingLeft - slider.paddingRight) * .37f
            val y = slider.height / 2f
            val started = SystemClock.uptimeMillis()
            listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP).forEachIndexed { index, action ->
                val event = MotionEvent.obtain(started, started + index * 10L, action, x, y, 0)
                try { assertTrue(slider.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            assertTrue("A real user touch moves the intensity away from 100%", slider.progress in 20..60)
            val selected = slider.progress
            assertEquals(selected, FeedbackHaptics.activationStrengthPercent(isolated))
            assertEquals(100, FeedbackHaptics.toolbarStrengthPercent(isolated))
            assertEquals(100, FeedbackHaptics.drawingStrengthPercent(isolated))
            settings.refresh()
            assertEquals(selected, slider.progress)
            assertFalse(slider.isHapticFeedbackEnabled)
        }
    }
}
