package com.plasticbuild.ripple.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import com.plasticbuild.ripple.SourcePatternStatus
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual controls with a bounded fake backend: no network, models or user preferences. */
@RunWith(AndroidJUnit4::class)
class SourcePatternSettingsInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val timeout = Timeout(90, TimeUnit.SECONDS)

    private class FakeActions(initial: SourcePatternStatus = SourcePatternStatus()) : SourcePatternSettingsActions {
        override val state = MutableStateFlow(initial)
        val checks = AtomicInteger()
        val resets = AtomicInteger()
        val cancelled = AtomicInteger()
        val savedUrls = CopyOnWriteArrayList<String>()
        val nextReply = CompletableDeferred<SourcePatternStatus>()
        @Volatile var configureError: String? = null
        override fun refresh(context: Context) = state.value
        override fun configure(context: Context, url: String): SourcePatternStatus {
            savedUrls += url
            configureError?.let { throw IllegalArgumentException(it) }
            return state.value.copy(feedUrl = url.trim(), error = null).also { state.value = it }
        }
        override suspend fun check(context: Context): SourcePatternStatus {
            val before = state.value
            checks.incrementAndGet()
            state.value = before.copy(busy = true, error = null)
            try {
                return nextReply.await().copy(busy = false).also { state.value = it }
            } catch (failure: CancellationException) {
                cancelled.incrementAndGet(); state.value = before.copy(busy = false)
                throw failure
            }
        }
        override fun reset(context: Context): SourcePatternStatus {
            resets.incrementAndGet()
            return state.value.copy(version = 0, lastUpdateMillis = null, usingBundled = true, error = null)
                .also { state.value = it }
        }
    }

    private fun installed() = SourcePatternStatus(feedUrl = "https://updates.example.test/patterns.json",
        version = 7, lastUpdateMillis = 1_700_000_000_000L, usingBundled = false)

    private fun show(actions: FakeActions, expanded: Boolean = true) {
        compose.setContent {
            MaterialTheme { Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                SourcePatternSettings(initiallyExpanded = expanded, actions = actions)
            } }
        }
        if (expanded) compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("Save URL") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitUnlocked() {
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Save URL") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun openingAndExpandingWithoutAFeedNeverFetchesOrConfiguresAnything() {
        val actions = FakeActions()
        show(actions, expanded = false)
        compose.onNodeWithText("HTTPS update-feed URL").assertDoesNotExist()
        compose.onNodeWithTag("source-pattern-toggle").performClick()
        waitUnlocked()
        compose.onNodeWithTag("source-pattern-url").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Check update").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Last successful update: Never").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Status: No update feed configured").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("source-pattern-toggle").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(0, actions.checks.get()); assertEquals(0, actions.resets.get())
            assertTrue(actions.savedUrls.isEmpty()); assertEquals("", actions.state.value.feedUrl)
        }
    }

    @Test fun unsavedUrlDraftSurvivesRecreationWithoutSavingOrFetching() {
        val actions = FakeActions(installed())
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            MaterialTheme { Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                SourcePatternSettings(initiallyExpanded = true, actions = actions)
            } }
        }
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Save URL") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        val draft = "https://another.example.test/manual.json"
        compose.onNodeWithTag("source-pattern-url").performScrollTo().performTextReplacement(draft)
        restoration.emulateSavedInstanceStateRestore()
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Save URL") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("source-pattern-url").assertTextContains(draft)
        compose.onNodeWithText("Check update").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(installed(), actions.state.value)
            assertTrue(actions.savedUrls.isEmpty()); assertEquals(0, actions.checks.get())
        }
    }

    @Test fun saveOnlyConfiguresAndRejectedUrlKeepsPreviousFeedAndPatterns() {
        val actions = FakeActions(installed())
        show(actions)
        val saved = "https://second.example.test/patterns.json"
        compose.onNodeWithTag("source-pattern-url").performScrollTo().performTextReplacement(saved)
        compose.onNodeWithText("Check update").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Save URL").performScrollTo().performClick()
        compose.waitUntil(10_000) { actions.state.value.feedUrl == saved }
        waitUnlocked()
        compose.onNodeWithText("Check update").assertIsEnabled()
        compose.runOnIdle {
            assertEquals(listOf(saved), actions.savedUrls.toList())
            assertEquals(7L, actions.state.value.version); assertEquals(0, actions.checks.get())
            actions.configureError = "Use an HTTPS update-feed URL without credentials."
        }
        compose.onNodeWithTag("source-pattern-url").performScrollTo().performTextReplacement("http://insecure.example.test/feed.json")
        compose.onNodeWithText("Save URL").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Use an HTTPS update-feed URL without credentials.")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Use an HTTPS update-feed URL without credentials.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Check update").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(saved, actions.state.value.feedUrl); assertEquals(7L, actions.state.value.version)
            assertEquals(installed().lastUpdateMillis, actions.state.value.lastUpdateMillis)
            assertEquals(0, actions.checks.get()); assertEquals(0, actions.resets.get())
            actions.configureError = null
        }
        compose.onNodeWithTag("source-pattern-url").performScrollTo().performTextReplacement("")
        compose.onNodeWithText("Save URL").performScrollTo().performClick()
        compose.waitUntil(10_000) { actions.state.value.feedUrl.isEmpty() }
        waitUnlocked()
        compose.onNodeWithText("Check update").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(7L, actions.state.value.version); assertEquals(0, actions.checks.get()) }
    }

    @Test fun explicitCheckDisablesAllMutationControlsAndShowsNewVersionAndDate() {
        val actions = FakeActions(installed())
        show(actions)
        compose.onNodeWithText("Check update").performScrollTo().performClick()
        compose.waitUntil(10_000) { actions.checks.get() == 1 && actions.state.value.busy }
        compose.onNodeWithText("Save URL").assertIsNotEnabled()
        compose.onNodeWithText("Check update").assertIsNotEnabled()
        compose.onNodeWithText("Reset bundled patterns").assertIsNotEnabled()
        compose.onNodeWithTag("source-pattern-url").assertIsNotEnabled()
        compose.onNodeWithText("Status: Checking update…").performScrollTo().assertIsDisplayed()
        val updated = installed().copy(version = 8, lastUpdateMillis = 1_700_000_060_000L)
        compose.runOnIdle { actions.nextReply.complete(updated) }
        compose.waitUntil(10_000) { actions.state.value.version == 8L && !actions.state.value.busy }
        waitUnlocked()
        compose.onNodeWithText("Saved patterns · Version 8").performScrollTo().assertIsDisplayed()
        val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(updated.lastUpdateMillis!!))
        compose.onNodeWithText("Last successful update: $date").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Check update").performScrollTo().assertIsEnabled()
        compose.runOnIdle { assertEquals(1, actions.checks.get()); assertTrue(actions.savedUrls.isEmpty()) }
    }

    @Test fun failedCheckShowsErrorAndPreservesLastValidatedVersionAndDateWithoutRetry() {
        val previous = installed()
        val actions = FakeActions(previous)
        show(actions)
        compose.onNodeWithText("Check update").performScrollTo().performClick()
        compose.waitUntil(10_000) { actions.checks.get() == 1 }
        compose.runOnIdle { actions.nextReply.complete(previous.copy(error = "The update feed contains invalid patterns.")) }
        compose.waitUntil(10_000) { actions.state.value.error != null && !actions.state.value.busy }
        waitUnlocked()
        compose.onNodeWithText("The update feed contains invalid patterns.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Saved patterns · Version 7").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("source-pattern-toggle").performClick()
        compose.onNodeWithTag("source-pattern-toggle").performClick()
        compose.runOnIdle {
            assertEquals(1, actions.checks.get()); assertEquals(7L, actions.state.value.version)
            assertEquals(previous.lastUpdateMillis, actions.state.value.lastUpdateMillis)
            assertEquals(previous.feedUrl, actions.state.value.feedUrl); assertFalse(actions.state.value.usingBundled)
        }
    }

    @Test fun resetRestoresBundledVersionAndKeepsSavedFeedWithoutContactingIt() {
        val actions = FakeActions(installed())
        show(actions)
        compose.onNodeWithText("Reset bundled patterns").performScrollTo().performClick()
        compose.waitUntil(10_000) { actions.state.value.usingBundled }
        waitUnlocked()
        compose.onNodeWithText("Bundled patterns · Version 0").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Last successful update: Never").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, actions.resets.get()); assertEquals(0, actions.checks.get())
            assertEquals(installed().feedUrl, actions.state.value.feedUrl); assertTrue(actions.savedUrls.isEmpty())
        }
    }

    @Test fun closingDuringManualCheckCancelsAndReopeningDoesNotResend() {
        val previous = installed()
        val actions = FakeActions(previous)
        var visible by mutableStateOf(true)
        compose.setContent {
            MaterialTheme { Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                if (visible) SourcePatternSettings(initiallyExpanded = true, actions = actions) else Text("Panel closed")
            } }
        }
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Check update") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Check update").performScrollTo().performClick()
        compose.waitUntil(10_000) { actions.checks.get() == 1 && actions.state.value.busy }
        compose.runOnIdle { visible = false }
        compose.onNodeWithText("Panel closed").assertIsDisplayed()
        compose.waitUntil(10_000) { actions.cancelled.get() == 1 && !actions.state.value.busy }
        compose.runOnIdle { assertEquals(previous, actions.state.value); visible = true }
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Check update") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { assertEquals(1, actions.checks.get()); assertEquals(previous, actions.state.value) }
    }
}
