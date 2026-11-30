package com.plasticbuild.ripple.ui

import android.app.UiAutomation
import android.app.ActivityManager
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.MainActivity
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import com.plasticbuild.ripple.DeveloperOptions
import com.plasticbuild.ripple.FirstRunSetupPreferences
import com.plasticbuild.ripple.InterfaceAnimations
import com.plasticbuild.ripple.SettingsSession
import com.plasticbuild.ripple.HomeLauncherActions
import com.plasticbuild.ripple.LumoSupport
import com.plasticbuild.ripple.LumoMessage
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit

/** Real main/settings navigation, with no question submitted or setup changed.
 * Opt in only on the prepared synthetic device: -e betaHomeNavigation synthetic.
 * Developer visibility and the animation preference are restored after each test.
 */
@RunWith(AndroidJUnit4::class)
class BetaHomeNavigationInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val timeout = Timeout(90, TimeUnit.SECONDS)
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val previous = linkedMapOf<String, Any?>()
    private var scenario: ActivityScenario<MainActivity>? = null
    private var hostTaskId = -1
    private var prepared = false
    private var setupBefore = false
    private var accessibilityBefore = false

    @Before fun prepare() {
        assumeTrue("Actual main navigation runs only on the prepared synthetic device",
            InstrumentationRegistry.getArguments().getString("betaHomeNavigation") == "synthetic")
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        setupBefore = FirstRunSetupPreferences.completed(app)
        accessibilityBefore = SettingsSession.accessibilityEnabled(app)
        assertTrue("Complete synthetic setup before this actual MainActivity test", setupBefore)
        assertTrue("Enable synthetic accessibility before this actual MainActivity test", accessibilityBefore)
        val preferences = app.getSharedPreferences("circle_custom", 0)
        listOf(DeveloperOptions.KEY, InterfaceAnimations.KEY).forEach { previous[it] = preferences.all[it] }
        prepared = true
        instrumentation.runOnMainSync {
            assertTrue(preferences.edit().putBoolean(DeveloperOptions.KEY, false)
                .putBoolean(InterfaceAnimations.KEY, false).commit())
        }
        // ActivityScenario identifies recreated instances by Intent.filterEquals.
        // Camera actions are consumed into ACTION_MAIN by the real host.
        scenario = ActivityScenario.launch(MainActivity.homeIntent(app).setAction(Intent.ACTION_MAIN))
        scenario!!.onActivity { hostTaskId = it.taskId }
        focusHost()
        assertHome()
    }

    @After fun restore() {
        if (!prepared) return
        try {
            // Close the real activity before restoring settings so no remembered
            // About tap count or current destination can leak to the next test.
            scenario?.close()
        } finally {
            instrumentation.runOnMainSync {
                val edit = app.getSharedPreferences("circle_custom", 0).edit()
                previous.forEach { (key, value) -> when (value) {
                    null -> edit.remove(key)
                    is Boolean -> edit.putBoolean(key, value)
                    else -> error("Unexpected navigation preference type: $key")
                } }
                assertTrue(edit.commit())
            }
            assertEquals("First-run setup must remain unchanged", setupBefore, FirstRunSetupPreferences.completed(app))
            assertEquals("Accessibility must remain unchanged", accessibilityBefore, SettingsSession.accessibilityEnabled(app))
        }
    }

    @Test fun homeLogoAboutToolbarBackReturnsDirectlyHome() {
        openAboutFromHome()
        compose.onNodeWithContentDescription("Back").performClick()
        assertHome()
        compose.onNodeWithText("Activate overlay").assertDoesNotExist()
    }

    @Test fun homeLogoAboutSystemBackReturnsDirectlyHome() {
        openAboutFromHome()
        focusHost()
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        assertHome()
        compose.onNodeWithText("Activate overlay").assertDoesNotExist()
    }

    @Test fun tenAboutLogoTapsUnlockDeveloperMenuAndHideRemovesIt() {
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Developer options").assertDoesNotExist()
        compose.onNodeWithText("About Ripple").performScrollTo().performClick()
        val logo = compose.onNodeWithTag("about-ripple-logo").assertIsDisplayed()
        repeat(9) { logo.performClick() }
        compose.runOnIdle { assertFalse("Nine taps must not unlock diagnostics", DeveloperOptions.enabled(app)) }
        logo.performClick()
        compose.runOnIdle { assertTrue("The tenth logo tap unlocks diagnostics", DeveloperOptions.enabled(app)) }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Developer options").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("Hide Developer options").performScrollTo().performClick()
        compose.runOnIdle { assertFalse("Hide locks diagnostics again", DeveloperOptions.enabled(app)) }
        compose.onNodeWithText("Activate overlay").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Developer options").assertDoesNotExist()
    }

    @Test fun cameraShortcutPreparationSurvivesRealActivityRecreationWithoutSending() {
        val originalUrl = LumoSupport.homeUrl(app)
        val originalChat = requireNotNull(LumoSupport.conversation(originalUrl))
        assumeTrue("Rotation fixture requires the synthetic device's empty home draft",
            originalChat.messages.isEmpty() && originalChat.stagedAttachments.isEmpty() && originalChat.draft.isBlank())
        val originalSave = LumoSupport.saveChat
        val saveGate = CompletableDeferred<Unit>()
        val saves = AtomicInteger()
        var originalHost: MainActivity? = null
        try {
            compose.runOnIdle {
                // Hold the actual history-save boundary that previously outlived
                // MainActivity's lifecycleScope job. The fixture is never sent.
                LumoSupport.saveChat = { _, _ -> saves.incrementAndGet(); saveGate.await() }
            }
            scenario!!.onActivity { host ->
                originalHost = host
                // Direct fixture insertion avoids scheduling a typing autosave;
                // no user request is submitted to a model or online assistant.
                originalChat.messages += LumoMessage("assistant", "Synthetic launcher rotation history fixture")
                // Preserve the Scenario launch filters when the host consumes this
                // action, but replace Scenario's CLEAR_TASK/NEW_TASK launch flags:
                // a launcher delivery must reach this host's onNewIntent, not clear it.
                host.startActivity(Intent(host.intent).setAction(HomeLauncherActions.ACTION_CAMERA)
                    .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
            compose.waitUntil(10_000) { saves.get() == 1 && LumoSupport.homeLoading }
            scenario!!.onActivity { host ->
                assertSame("Camera shortcut must be delivered to the existing host", originalHost, host)
                assertFalse(host.isFinishing)
            }
            scenario!!.recreate()
            scenario!!.onActivity { host ->
                assertNotSame("Recreation must create a new actual MainActivity", originalHost, host)
                assertEquals("Recreation must retain the original Android task", hostTaskId, host.taskId)
                assertFalse(host.isFinishing)
            }
            compose.onNodeWithTag("home-header").assertIsDisplayed()
            assertTrue("The same draft save must still be pending after recreation", LumoSupport.homeLoading)
            assertNull(HomeLauncherActions.pendingCamera.value)
            // Complete while no host is resumed so this test observes the queued
            // bound target without opening an external camera or sending a photo.
            // Use actual Home rather than Scenario.moveToState(CREATED), which
            // launches a test EmptyActivity and can leave that window above Ripple.
            pressHome()
            awaitCondition("The recreated host must stop after real Home") {
                scenario!!.state == Lifecycle.State.CREATED
            }
            saveGate.complete(Unit)
            awaitCondition("The recreated request must queue a conversation-bound capture") {
                HomeLauncherActions.pendingCamera.value != null
            }
            val target = requireNotNull(HomeLauncherActions.pendingCamera.value)
            assertNotEquals(originalUrl, target)
            assertEquals(LumoSupport.homeUrl(app), target)
            assertEquals("Rotation must not save/reset the draft a second time", 1, saves.get())
            val fresh = requireNotNull(LumoSupport.conversation(target))
            assertEquals(0, fresh.submitted)
            assertTrue(fresh.messages.isEmpty())
            assertTrue(fresh.stagedAttachments.isEmpty())
        } finally {
            try {
                // Cancel before releasing a failed fixture, otherwise a resumed
                // host could consume a just-completed capture during cleanup.
                try { instrumentation.runOnMainSync { HomeLauncherActions.cancelLauncherRequest() } }
                finally { saveGate.complete(Unit) }
                awaitCondition("The held history transition must settle during cleanup") { !LumoSupport.homeLoading }
            } finally {
                instrumentation.runOnMainSync {
                    if (LumoSupport.homeUrl(app) == originalUrl) originalChat.messages.clear()
                    LumoSupport.saveChat = originalSave
                }
            }
            // Restore the real task only after cancelling capture. Never mask a
            // body failure by trying to resume an already destroyed Scenario.
            if (scenario?.state != Lifecycle.State.DESTROYED) focusHost()
        }
    }

    /** Bring the existing task forward without launching another Activity or resetting the draft. */
    private fun focusHost() {
        val task = app.getSystemService(ActivityManager::class.java).appTasks.singleOrNull { it.taskInfo?.taskId == hostTaskId }
        assertNotNull("The actual MainActivity task must still exist", task)
        task!!.moveToFront()
        awaitCondition("The actual MainActivity must be resumed") { scenario!!.state == Lifecycle.State.RESUMED }
        awaitCondition("The actual MainActivity must own window focus") {
            var focused = false
            scenario!!.onActivity { focused = it.window.decorView.hasWindowFocus() }
            focused
        }
    }

    private fun pressHome() {
        val time = SystemClock.uptimeMillis()
        assertTrue(instrumentation.uiAutomation.injectInputEvent(KeyEvent(time, time, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME, 0), true))
        assertTrue(instrumentation.uiAutomation.injectInputEvent(KeyEvent(time, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HOME, 0), true))
    }

    /** State polling works with a stopped host; Compose synchronization needs a resumed root. */
    private fun awaitCondition(message: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (!ready()) {
            assertTrue(message, SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(10)
        }
    }

    private fun openAboutFromHome() {
        compose.onNode(hasText("Ripple") and hasClickAction()).assertIsDisplayed().performClick()
        compose.onNodeWithTag("about-ripple-logo").assertIsDisplayed()
        compose.onNodeWithText("About Ripple").assertIsDisplayed()
        compose.onNodeWithTag("home-composer", useUnmergedTree = true).assertDoesNotExist()
    }

    private fun assertHome() {
        compose.onNodeWithTag("home-header").assertIsDisplayed()
        compose.onNodeWithTag("home-composer", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").assertIsDisplayed()
        compose.onNodeWithTag("about-ripple-logo").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
    }
}
