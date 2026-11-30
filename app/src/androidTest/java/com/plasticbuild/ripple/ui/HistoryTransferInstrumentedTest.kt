package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.ChatRoutingSettings
import com.plasticbuild.ripple.ChatSummary
import com.plasticbuild.ripple.ProviderKind
import com.plasticbuild.ripple.ProviderRecord
import java.io.IOException
import java.util.UUID

/** Real History dialog, synthetic records only: no global history/session/transport is opened. */
@RunWith(AndroidJUnit4::class)
class HistoryTransferInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val preferenceName = "history-transfer-${UUID.randomUUID()}"
    private val isolated = object : ContextWrapper(base) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            base.getSharedPreferences(preferenceName, mode)
    }
    private val local = ProviderRecord("local", "Local AI", ProviderKind.LOCAL)
    private val lumo = ProviderRecord("lumo", "Lumo", ProviderKind.LUMO)
    private val chat = ChatSummary("00000000-0000-0000-0000-000000000001", "Synthetic saved chat",
        1L, 2L, "Synthetic summary", imageCount = 1, messageCount = 2, provider = "local")

    @After fun cleanup() { base.deleteSharedPreferences(preferenceName) }

    @Test fun localOnlyOffersOnlineCopyWithoutGrantingSend() {
        assertTrue(isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true).commit())
        val records = listOf(local, lumo,
            ProviderRecord("custom_gemini", "Gemini test", ProviderKind.GEMINI),
            ProviderRecord("custom_text", "Text only test", ProviderKind.OPENAI, vision = false),
            ProviderRecord("custom_disabled", "Disabled test", ProviderKind.CLAUDE, enabled = false))
        var selected by mutableStateOf<String?>(null)
        var busy by mutableStateOf(false)
        val copied = mutableListOf<String>()
        compose.setContent { MaterialTheme {
            HistoryTransferDialog(chat, records, localOnly = true, busy = busy,
                selectedProvider = selected, onSelect = { selected = it },
                currentProviders = { records }, onDismiss = {},
                onContinue = { copied += it.key })
        } }
        compose.onNodeWithText("Local AI").assertDoesNotExist()
        compose.onNodeWithText("Disabled test").assertDoesNotExist()
        compose.onNodeWithText("Gemini test").assertExists()
        compose.onNodeWithText("Text only test").assertIsNotEnabled()
        compose.onNodeWithText("Continue").assertIsNotEnabled()
        compose.onNodeWithText("Lumo").performScrollTo().performClick()
        compose.onNodeWithText("Continue").assertIsEnabled()
        compose.runOnIdle {
            assertTrue(copied.isEmpty())
            assertManualApprovalRequired()
            busy = true
        }
        compose.onNodeWithText("Continue").assertIsNotEnabled()
        compose.runOnIdle { busy = false }
        compose.onNodeWithText("Continue").performClick()
        compose.runOnIdle {
            assertEquals(listOf("lumo"), copied)
            assertManualApprovalRequired()
        }
    }

    @Test fun confirmationRechecksTheLiveConnectionBeforePreparingTheCopy() {
        val displayed = listOf(local, lumo)
        // Kept outside Compose state to model a registry change before its next UI frame.
        var latest = displayed
        var selected by mutableStateOf<String?>(null)
        var continued = 0
        compose.setContent { MaterialTheme {
            HistoryTransferDialog(chat, displayed, localOnly = true, busy = false,
                selectedProvider = selected, onSelect = { selected = it },
                currentProviders = { latest }, onDismiss = {}, onContinue = { continued++ })
        } }
        for (stale in listOf(listOf(local), listOf(local, lumo.copy(enabled = false)),
            listOf(local, lumo.copy(vision = false)))) {
            compose.onNodeWithText("Lumo").performScrollTo().performClick()
            compose.onNodeWithText("Continue").assertIsEnabled()
            compose.runOnIdle { latest = stale }
            compose.onNodeWithText("Continue").performClick()
            compose.onNodeWithText("Continue").assertIsNotEnabled()
            compose.runOnIdle { assertNull(selected); assertEquals(0, continued) }
        }
        compose.runOnIdle { latest = displayed }
        compose.onNodeWithText("Lumo").performScrollTo().performClick()
        compose.onNodeWithText("Continue").performClick()
        compose.runOnIdle { assertEquals(1, continued) }
    }

    private fun assertManualApprovalRequired() {
        assertTrue(ChatRoutingSettings.localOnly(isolated))
        assertTrue(runCatching { ChatRoutingSettings.requireAllowed(isolated, lumo) }
            .exceptionOrNull() is IOException)
    }
}
