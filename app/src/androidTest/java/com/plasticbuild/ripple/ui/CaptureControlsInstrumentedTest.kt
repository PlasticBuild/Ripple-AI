package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.*
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Exercise the actual assistant action row and the shared capture Ghost/Share controls. */
@RunWith(AndroidJUnit4::class)
class CaptureControlsInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "capture-controls-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    @After fun cleanup() { names.forEach { base.deleteSharedPreferences(prefix + it) } }

    @Test fun matchingCaptureAndAssistantControlsKeepTheirFootprintsAndHonorDisabledActions() {
        val busy = mutableStateOf(true)
        val hasScreen = mutableStateOf(false)
        val ghostEnabled = mutableStateOf(true)
        val calls = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated, LocalInterfaceAnimations provides false) {
                MaterialTheme {
                    var ghost by remember { mutableStateOf(false) }
                    Column {
                        Row {
                            GhostOverlayControl(ghost, ghostEnabled.value) { ghost = it; calls += "ghost" }
                            CaptureIconControl(Icons.Default.Share, "Share current screen") { calls += "share" }
                        }
                        AssistantControls(busy = busy.value, hasScreen = hasScreen.value, listening = false,
                            speaking = false, status = null, onDictate = { calls += "dictate" },
                            onCamera = { calls += "camera" }, onScreen = { calls += "screen" },
                            onSpeak = { calls += "speak" }, showMicrophone = false)
                    }
                }
            }
        }
        val ghost = compose.onNodeWithTag("overlay-ghost-toggle")
        val share = compose.onNodeWithContentDescription("Share current screen")
        val camera = compose.onNodeWithContentDescription("Take photo")
        val screen = compose.onNodeWithContentDescription("Attach current screen")
        val speak = compose.onNodeWithContentDescription("Read reply aloud offline")
        compose.onNodeWithContentDescription("Assistant voice options").assertDoesNotExist()
        listOf(ghost, share, camera, screen, speak).forEach {
            it.assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
        }
        val shareBounds = share.fetchSemanticsNode().boundsInRoot
        ghost.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assertIsOff().performClick().assertIsOn()
        assertEquals("Privacy does not move its neighboring control", shareBounds, share.fetchSemanticsNode().boundsInRoot)
        camera.assertIsNotEnabled().performTouchInput { click() }
        screen.assertIsNotEnabled().performTouchInput { click() }
        share.performClick()
        speak.performClick()
        compose.runOnIdle {
            assertEquals(listOf("ghost", "share", "speak"), calls)
            ghostEnabled.value = false
            busy.value = false
            hasScreen.value = true
        }
        ghost.assertIsNotEnabled().performTouchInput { click() }
        camera.assertIsEnabled().performClick()
        screen.assertIsEnabled().performClick()
        ghost.assertIsOn()
        compose.runOnIdle { assertEquals(listOf("ghost", "share", "speak", "camera", "screen"), calls) }
    }
}
