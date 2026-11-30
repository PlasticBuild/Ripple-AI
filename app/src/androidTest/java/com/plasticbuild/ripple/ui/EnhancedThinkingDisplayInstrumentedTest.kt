package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.*
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class EnhancedThinkingDisplayInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "enhanced-thinking-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    @After fun cleanup() { names.forEach { base.deleteSharedPreferences(prefix + it) } }

    @Test fun defaultsOffAndChangesLiveWithoutChangingOtherPreferences() {
        isolated.getSharedPreferences("circle_custom", 0).edit().putBoolean("local_only", true).commit()
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            val enabled = rememberEnhancedThinkingEnabled()
            Column {
                EnhancedThinkingSettings()
                if (enabled) EnhancedThinkingActivity(listOf("Thinking locally…"), emptyList(), MaterialTheme.colorScheme.onSurface)
            }
        } } }
        compose.onNodeWithTag("enhanced-thinking-enabled").assertIsOff().performClick().assertIsOn()
        compose.onNodeWithTag("enhanced-thinking-activity").assertIsDisplayed()
        compose.runOnIdle { EnhancedThinkingPreferences.setEnabled(isolated, false) }
        compose.onNodeWithTag("enhanced-thinking-activity").assertDoesNotExist()
        compose.onNodeWithTag("enhanced-thinking-enabled").assertIsOff()
        compose.runOnIdle { assertTrue(isolated.getSharedPreferences("circle_custom", 0).getBoolean("local_only", false)) }
    }

    @Test fun activityShowsOnlyCurrentAppStagesAndSafeToolLabels() {
        compose.setContent { MaterialTheme {
            EnhancedThinkingActivity(listOf("Preparing your answer…", "reasoning_content: private"),
                listOf(ToolEvent("Document tools", ToolPhase.SUCCEEDED), ToolEvent("https://secret.invalid", ToolPhase.FAILED)),
                MaterialTheme.colorScheme.onSurface)
        } }
        compose.onNodeWithText("Preparing your answer…").assertIsDisplayed()
        compose.onNodeWithText("Document tools · Completed").assertIsDisplayed()
        compose.onNodeWithText("Assistant tool · Failed").assertIsDisplayed()
        compose.onNodeWithText("reasoning_content: private").assertDoesNotExist()
        compose.onNodeWithText("https://secret.invalid").assertDoesNotExist()
    }

    @Test fun retiringOrPreparingATurnDoesNotShowOldToolActivity() {
        val preparing = mutableStateOf(false)
        val running = mutableStateOf(true)
        compose.setContent { MaterialTheme {
            EnhancedThinkingActivity(listOf("Thinking locally…"), listOf(ToolEvent("PDF editor", ToolPhase.STARTED)),
                MaterialTheme.colorScheme.onSurface, preparing.value, running.value)
        } }
        compose.onNodeWithText("PDF editor · Started").assertIsDisplayed()
        compose.runOnIdle { preparing.value = true }
        compose.onNodeWithText("Preparing attachment").assertIsDisplayed()
        compose.onNodeWithText("PDF editor · Started").assertDoesNotExist()
        compose.onNodeWithText("Thinking locally…").assertDoesNotExist()
        compose.runOnIdle { running.value = false }
        compose.onNodeWithTag("enhanced-thinking-activity").assertDoesNotExist()
    }

    @Test fun activityUsesNormalBodyTextAndAvailableBubbleWidthInsteadOfShrinkingText() {
        val stage = "Preparing the current answer and checking relevant local tools"
        compose.setContent { MaterialTheme(typography = MaterialTheme.typography.copy(
            bodyMedium = MaterialTheme.typography.bodyMedium.copy(fontSize = 20.sp, lineHeight = 28.sp))) {
            Box(Modifier.width(320.dp)) {
                EnhancedThinkingActivity(listOf(stage), emptyList(), MaterialTheme.colorScheme.onSurface)
            }
        } }
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(stage).performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        assertEquals(1, layouts.size)
        assertEquals(20.sp, layouts.single().layoutInput.style.fontSize)
        assertEquals(28.sp, layouts.single().layoutInput.style.lineHeight)
        assertTrue("Normal text wraps rather than being reduced to fit", layouts.single().lineCount > 1)
        compose.onNodeWithTag("enhanced-thinking-activity").assertWidthIsEqualTo(320.dp)
    }
}
