package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import com.plasticbuild.ripple.FirstRunSetupPreferences
import com.plasticbuild.ripple.LocalInterfaceAnimations
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SettingsSetupCardInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "settings-card-test-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    @After fun cleanup() { names.forEach { base.getSharedPreferences(prefix + it, 0).edit().clear().commit() } }

    @Test fun setupIsOneSeparateCardAboveCategoriesWithSearchAtTheBottom() {
        var opened: String? = null
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            SettingsIndex("", {}) { category, _ -> opened = category }
        } } }
        val search = compose.onNodeWithTag("settings-search").fetchSemanticsNode().boundsInRoot
        val card = compose.onNodeWithTag("settings-preference-setup").fetchSemanticsNode().boundsInRoot
        val group = compose.onNodeWithTag("settings-category-group").fetchSemanticsNode().boundsInRoot
        assertTrue(card.bottom < group.top); assertTrue("Settings search stays below the scrolling content", search.top > card.bottom)
        compose.onAllNodesWithText("Preference setup").assertCountEquals(1)
        compose.onNodeWithText("Preference setup").performClick()
        compose.runOnIdle { assertEquals("preferences", opened); assertFalse(FirstRunSetupPreferences.completed(isolated)) }
    }

    @Test fun completedCardStaysHiddenAfterSettingsRecompositionAndSearch() {
        FirstRunSetupPreferences.skip(isolated)
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            var query by remember { mutableStateOf("") }
            SettingsIndex(query, { query = it }) { _, _ -> }
        } } }
        compose.onNodeWithTag("settings-preference-setup").assertDoesNotExist()
        compose.onNodeWithTag("settings-search").performTextInput("preference setup")
        compose.onNodeWithText("Review preference setup").assertDoesNotExist()
        compose.onNodeWithTag("settings-preference-setup").assertDoesNotExist()
    }

    @Test fun returningAfterCompletionAnimatesExistingSpaceBeforeRemovingCard() {
        var returned by mutableStateOf(false)
        var dismissed = 0
        compose.mainClock.autoAdvance = false
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated, LocalInterfaceAnimations provides true) { MaterialTheme {
            if (!returned) Text("Reviewing setup")
            else SettingsIndex("", {}, animateSetupDismissal = true, onSetupDismissed = { dismissed++ }) { _, _ -> }
        } } }
        compose.runOnIdle { FirstRunSetupPreferences.skip(isolated); returned = true }
        compose.mainClock.advanceTimeByFrame()
        val before = compose.onNodeWithTag("settings-category-group").fetchSemanticsNode().boundsInRoot.top
        compose.mainClock.advanceTimeBy(160)
        val during = compose.onNodeWithTag("settings-category-group").fetchSemanticsNode().boundsInRoot.top
        compose.mainClock.advanceTimeBy(400)
        val after = compose.onNodeWithTag("settings-category-group").fetchSemanticsNode().boundsInRoot.top
        assertTrue("The list must move during the return animation", during < before)
        assertTrue("The list must finish above its intermediate position", after < during)
        compose.onNodeWithTag("settings-preference-setup").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, dismissed) }
    }

    @Test fun disabledAnimationsReturnImmediatelyWithoutRecreatingTheOldCardFootprint() {
        var returned by mutableStateOf(false)
        var dismissed = 0
        compose.mainClock.autoAdvance = false
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated, LocalInterfaceAnimations provides false) { MaterialTheme {
            if (!returned) Text("Reviewing setup")
            else SettingsIndex("", {}, animateSetupDismissal = true, onSetupDismissed = { dismissed++ }) { _, _ -> }
        } } }
        compose.runOnIdle { FirstRunSetupPreferences.skip(isolated); returned = true }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("settings-preference-setup").assertDoesNotExist()
        val first = compose.onNodeWithTag("settings-category-group").fetchSemanticsNode().boundsInRoot.top
        compose.runOnIdle { assertEquals("Completion does not wait for an animation", 1, dismissed) }
        compose.mainClock.advanceTimeBy(160)
        val during = compose.onNodeWithTag("settings-category-group").fetchSemanticsNode().boundsInRoot.top
        compose.mainClock.advanceTimeBy(400)
        val after = compose.onNodeWithTag("settings-category-group").fetchSemanticsNode().boundsInRoot.top
        assertEquals("The initial return frame already has the final layout", first, during, .01f)
        assertEquals("No deferred shrink or layout jump occurs", first, after, .01f)
        compose.onNodeWithTag("settings-preference-setup").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, dismissed) }
    }
}
