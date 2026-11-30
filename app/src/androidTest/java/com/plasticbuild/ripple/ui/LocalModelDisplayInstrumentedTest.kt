package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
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
class LocalModelDisplayInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "local-model-display-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    private val router = LocalModelExecution(LocalModelExecutionPhase.ROUTING, "LFM2.5-VL-450M",
        "LFM2.5-VL-450M-Q8_0.gguf", "a".repeat(40))
    private val answer = LocalModelExecution(LocalModelExecutionPhase.ANSWER, "Qwen3.5-0.8B",
        "Qwen3.5-0.8B-Q8_0.gguf", "b".repeat(40))
    @After fun cleanup() { names.forEach { base.deleteSharedPreferences(prefix + it) } }

    @Test fun defaultOffAndLiveChoicePreserveOtherPreferences() {
        isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(EnhancedThinkingPreferences.KEY, true).putBoolean("local_automatic_tasking", false).commit()
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            Column {
                LocalModelDisplaySettings()
                LocalModelActivity(answer, rememberLocalModelDisplayEnabled(), true, false,
                    RequestPhase.RUNNING, true, MaterialTheme.colorScheme.onSurface)
            }
        } } }
        compose.onNodeWithTag("show-local-model-enabled").assertIsOff()
        compose.onNodeWithTag("local-model-activity").assertDoesNotExist()
        compose.onNodeWithTag("show-local-model-enabled").performClick().assertIsOn()
        compose.onNodeWithText(answer.name).assertIsDisplayed()
        compose.runOnIdle { LocalModelDisplayPreferences.setEnabled(isolated, false) }
        compose.onNodeWithTag("local-model-activity").assertDoesNotExist()
        compose.onNodeWithTag("show-local-model-enabled").assertIsOff()
        compose.runOnIdle {
            assertTrue(EnhancedThinkingPreferences.isEnabled(isolated))
            assertFalse(isolated.getSharedPreferences("circle_custom", 0).getBoolean("local_automatic_tasking", true))
        }
    }

    @Test fun routingThenAnswerShowsTheExactCurrentIdentity() {
        val execution = mutableStateOf<LocalModelExecution?>(router)
        compose.setContent { MaterialTheme {
            LocalModelActivity(execution.value, true, true, false, RequestPhase.RUNNING, true,
                MaterialTheme.colorScheme.onSurface)
        } }
        compose.onNodeWithText("Task router").assertIsDisplayed()
        listOf(router.name, router.variant, router.revision).forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.runOnIdle { execution.value = answer }
        compose.onNodeWithText("Task router").assertDoesNotExist()
        compose.onNodeWithText(router.name).assertDoesNotExist()
        compose.onNodeWithText("Answer model").assertIsDisplayed()
        listOf(answer.name, answer.variant, answer.revision).forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        val imported = LocalModelExecution(LocalModelExecutionPhase.ANSWER, "Imported model", "My local pack", "c".repeat(64))
        compose.runOnIdle { execution.value = imported }
        listOf(imported.name, imported.variant, imported.revision).forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onNodeWithText(answer.name).assertDoesNotExist()
    }

    @Test fun inactivePreparingOrOnlineResponseCannotShowAnOldModel() {
        val execution = mutableStateOf<LocalModelExecution?>(answer)
        val busy = mutableStateOf(true)
        val preparing = mutableStateOf(false)
        val phase = mutableStateOf<RequestPhase?>(RequestPhase.RUNNING)
        val local = mutableStateOf(true)
        compose.setContent { MaterialTheme {
            LocalModelActivity(execution.value, true, busy.value, preparing.value, phase.value, local.value,
                MaterialTheme.colorScheme.onSurface)
        } }
        compose.onNodeWithText(answer.name).assertIsDisplayed()
        compose.runOnIdle { preparing.value = true }
        compose.onNodeWithTag("local-model-activity").assertDoesNotExist()
        compose.runOnIdle { preparing.value = false; local.value = false }
        compose.onNodeWithTag("local-model-activity").assertDoesNotExist()
        compose.runOnIdle { local.value = true; phase.value = RequestPhase.COMPLETED }
        compose.onNodeWithTag("local-model-activity").assertDoesNotExist()
        compose.runOnIdle { phase.value = RequestPhase.RUNNING; busy.value = false }
        compose.onNodeWithTag("local-model-activity").assertDoesNotExist()
        compose.runOnIdle { busy.value = true; execution.value = null }
        compose.onNodeWithTag("local-model-activity").assertDoesNotExist()
        compose.runOnIdle { execution.value = answer.copy(variant = "/private/model.gguf") }
        compose.onNodeWithTag("local-model-activity").assertDoesNotExist()
    }
}
