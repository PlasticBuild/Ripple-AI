package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LocalReplyLimitInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "reply-limit-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    @After fun cleanup() { names.forEach { base.deleteSharedPreferences(prefix + it) } }

    @Test fun developerTextboxRequiresAValidExplicitApplyAndKeepsOtherSettings() {
        val prefs = isolated.getSharedPreferences("circle_custom", 0)
        prefs.edit().putBoolean("local_only", true).commit()
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme { LocalReplyLimitSettings() } } }
        compose.onNodeWithTag("local-reply-limit-input").performTextReplacement("99999")
        compose.onNodeWithTag("local-reply-limit-save").assertIsNotEnabled()
        assertEquals(300, LocalReplyLimitPreferences.limit(isolated))
        compose.onNodeWithTag("local-reply-limit-input").performTextReplacement("500")
        assertEquals(300, LocalReplyLimitPreferences.limit(isolated))
        compose.onNodeWithTag("local-reply-limit-save").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(500, LocalReplyLimitPreferences.limit(isolated)); assertTrue(prefs.getBoolean("local_only", false)) }
    }

    @Test fun inChatThinkingChangesTheNextReplyOnlyAndIsSeparateFromThinkingDisplay() {
        val admitted = LocalReplyLimitPreferences.capture(isolated)
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme { LocalThinkingModeMenuRow() } } }
        compose.onNodeWithTag("local-thinking-mode").assertIsOff().performClick().assertIsOn()
        compose.runOnIdle {
            assertEquals(LocalReplyPolicy(300), admitted)
            assertEquals(LocalReplyPolicy(null, true), LocalReplyLimitPreferences.capture(isolated))
            assertFalse(EnhancedThinkingPreferences.isEnabled(isolated))
        }
    }
}
