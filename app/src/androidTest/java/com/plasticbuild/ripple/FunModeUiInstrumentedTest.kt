package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.ui.FunModeSettingsDialog
import com.plasticbuild.ripple.ui.FunModeTipDialog
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Real Compose bindings with an isolated preference namespace and synthetic backend. */
@RunWith(AndroidJUnit4::class)
class FunModeUiInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val prefix = "fun-mode-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private lateinit var isolated: Context
    private val opened = mutableListOf<Intent>()
    private val chats = mutableListOf<LumoConversation>()

    @Before fun prepare() {
        val host = compose.activity
        isolated = object : ContextWrapper(host) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(names) { names += name }
                return host.getSharedPreferences(prefix + name, mode)
            }
            override fun startActivity(intent: Intent) { synchronized(opened) { opened += intent } }
        }
        isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean("chat_history_saving", false)
            // This isolated ContextWrapper is not an Application and cannot own the
            // production foreground-service lifecycle. Exercise the direct fake backend.
            .putBoolean("chat_background_responses", false).commit()
    }

    @After fun cleanup() {
        compose.runOnUiThread { chats.forEach { it.close() } }
        compose.waitForIdle()
        synchronized(names) { names.toList() }.forEach { compose.activity.deleteSharedPreferences(prefix + it) }
    }

    @Test fun developerSelectionOnlyChangesOnApplyAndIsExclusive() {
        val visible = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                MaterialTheme { if (visible.value) FunModeSettingsDialog { visible.value = false } }
            }
        }
        compose.onNodeWithTag("fun-mode-off").assertIsSelected()
        compose.onNodeWithTag("fun-mode-jj").performScrollTo().performClick()
        compose.onNodeWithTag("fun-mode-jj").assertIsSelected()
        compose.onNodeWithTag("fun-mode-jj-venmo").performScrollTo().assertIsOff().performClick()
        compose.runOnIdle { assertEquals(FunMode.OFF, FunModePreferences.selection(isolated)) }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle {
            assertEquals(FunMode.OFF, FunModePreferences.selection(isolated))
            assertFalse(FunModePreferences.jjVenmo(isolated))
            visible.value = true
        }
        compose.onNodeWithTag("fun-mode-jj").performScrollTo().performClick()
        compose.onNodeWithTag("fun-mode-jj-venmo").performScrollTo().assertIsOff().performClick()
        compose.onNodeWithTag("fun-mode-apply").performClick()
        compose.runOnIdle {
            assertEquals(FunMode.JJ, FunModePreferences.selection(isolated))
            assertTrue(FunModePreferences.jjVenmo(isolated))
        }
    }

    @Test fun percentagesDismissWithoutPaymentAndCustomOpensConfiguredPortal() {
        val visible = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                MaterialTheme { if (visible.value) FunModeTipDialog { visible.value = false } }
            }
        }
        compose.onNodeWithText("Optional Tip").assertIsDisplayed()
        compose.onNodeWithText("Preset tips are for fun; no payment is taken. Custom amount opens Ripple's donation page.").assertIsDisplayed()
        compose.onNodeWithTag("fun-tip-15").performClick()
        compose.onNodeWithTag("fun-tip-custom").assertDoesNotExist()
        compose.runOnIdle { assertTrue(opened.isEmpty()); visible.value = true }
        compose.onNodeWithTag("fun-tip-custom").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(1, opened.size)
            assertEquals(Intent.ACTION_VIEW, opened.single().action)
            assertEquals(DonationView.destination(isolated.getString(R.string.donation_url)), opened.single().data)
            FunModePreferences.saveJjVenmo(isolated, true)
            visible.value = true
        }
        compose.onNodeWithTag("fun-tip-custom").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(2, opened.size)
            assertEquals(Intent.ACTION_VIEW, opened.last().action)
            assertEquals("https://venmo.com/u/James-Carmichael-55", opened.last().data.toString())
        }
    }

    @Test fun realConversationShowsThirdAndSixthNoticesAndNewGhostStartsFresh() {
        FunModePreferences.save(isolated, FunMode.JJ)
        val completions = AtomicInteger()
        lateinit var ordinary: LumoConversation
        val current = mutableStateOf<LumoConversation?>(null)
        compose.runOnUiThread {
            ordinary = conversation(false, completions)
            current.value = ordinary
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                MaterialTheme { Surface(Modifier.fillMaxSize()) {
                    LumoChatContent("ripple-test://fun-mode", Modifier.fillMaxSize(), null,
                        home = true, conversationOverride = current.value)
                } }
            }
        }
        var thirdEvent: FunModeUiEvent? = null
        for (index in 1..6) {
            compose.runOnIdle { assertTrue(ordinary.send("Synthetic greeting number $index")) }
            compose.waitUntil(5_000) { !ordinary.busy && completions.get() == index }
            if (index % 3 == 0) {
                compose.runOnIdle {
                    if (index == 3) thirdEvent = ordinary.funModeNotice
                    else {
                        assertNotSame(thirdEvent, ordinary.funModeNotice)
                        ordinary.dismissFunModeNotice(requireNotNull(thirdEvent))
                        assertNotNull("A stale third-turn callback cannot dismiss the sixth-turn event", ordinary.funModeNotice)
                    }
                }
                compose.onNodeWithTag("fun-tip-dismiss").assertIsDisplayed().performClick()
            } else compose.onNodeWithTag("fun-tip-dismiss").assertDoesNotExist()
        }
        lateinit var ghost: LumoConversation
        compose.runOnIdle {
            ghost = conversation(true, completions)
            current.value = ghost
        }
        compose.onNodeWithTag("fun-tip-dismiss").assertDoesNotExist()
        compose.runOnIdle { assertTrue(ghost.send("Synthetic fresh ghost greeting")) }
        compose.waitUntil(5_000) { !ghost.busy && completions.get() == 7 }
        compose.onNodeWithTag("fun-tip-dismiss").assertDoesNotExist()
    }

    private fun conversation(ghost: Boolean, calls: AtomicInteger): LumoConversation =
        LumoConversation(isolated, null, null, homeChat = true, provider = ChatProvider.LUMO, ghost = ghost,
            completion = ChatCompletionBackend { _, _, _, _, update ->
                calls.incrementAndGet()
                "Synthetic hello".also { update(it) }
            }).also {
                // UI timing is deterministic; the five-outcome probability is tested in FunModesTest.
                LumoConversation::class.java.getDeclaredField("funModeSession").apply { isAccessible = true }
                    .set(it, FunModeSession { 0 })
                chats += it
            }
}
