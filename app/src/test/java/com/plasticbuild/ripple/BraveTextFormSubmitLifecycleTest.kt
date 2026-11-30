package com.plasticbuild.ripple

import android.content.Context
import android.webkit.ValueCallback
import android.webkit.WebView
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Actual native controller scheduling/claims, controlled JS callbacks only; no website or network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class BraveTextFormSubmitLifecycleTest {
    private class Page(context: Context) : WebView(context) {
        var capture = false
        val scheduled = mutableListOf<Pair<Runnable, Long>>()
        val scripts = mutableListOf<Pair<String, ValueCallback<String>?>>()
        override fun isAttachedToWindow(): Boolean = if (capture) true else super.isAttachedToWindow()
        override fun getUrl(): String = AskBraveBrowser.LANDING_URL
        override fun post(action: Runnable): Boolean = if (capture) { scheduled += action to 0L; true } else super.post(action)
        override fun postDelayed(action: Runnable, delayMillis: Long): Boolean = if (capture) { scheduled += action to delayMillis; true } else super.postDelayed(action, delayMillis)
        override fun removeCallbacks(action: Runnable): Boolean = if (capture) scheduled.removeAll { it.first === action } else super.removeCallbacks(action)
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) { scripts += script to resultCallback }
        fun poll() { val index = scheduled.indexOfFirst { it.second < 25_000 }; assertTrue(index >= 0); scheduled.removeAt(index).first.run() }
        fun expire() { val index = scheduled.indexOfFirst { it.second == 25_000L }; assertTrue(index >= 0); scheduled.removeAt(index).first.run() }
        fun result(index: Int, row: JSONObject) { requireNotNull(scripts[index].second).onReceiveValue(row.toString()) }
    }
    private fun row(state: String) = JSONObject().put("state", state)
    private val prompt = "Synthetic approved request"

    @Test fun claimPrecedesTheOnlyMutatingDispatchAndLostCallbackCannotResend() {
        val view = Page(RuntimeEnvironment.getApplication()).apply { capture = true }
        val state = BraveTextFormState(); state.bind(view)
        val attention = mutableListOf<String>(); var activated = 0
        val worker = BraveTextFormSubmit(view, prompt, state, current = { true }, activated = { activated++ }, attention = { attention += it })
        try {
            view.poll(); assertFalse(state.fillClaimed)
            assertEquals(BraveTextFormPolicy.discovery(prompt, false, state.documentMarker), view.scripts[0].first)
            view.result(0, row("ready_to_fill"))
            assertTrue("Ownership must be consumed before dispatching the possible send", state.fillClaimed)
            assertEquals(2, view.scripts.size)
            assertEquals(BraveTextFormPolicy.discovery(prompt, true, state.documentMarker), view.scripts[1].first)
            // Do not return the mutating callback. Only the original preparation timeout can finish it.
            view.expire()
            assertEquals(2, view.scripts.size); assertEquals(1, attention.size); assertEquals(0, activated)
            assertFalse(state.fillAcknowledged); assertFalse(state.claimFill(view)); assertTrue(view.scheduled.isEmpty())
            view.result(1, row("field_filled").put("roundsBefore", 0).put("userBubblesBefore", 0).put("fieldChars", prompt.length).put("fieldExact", true))
            assertFalse(state.fillAcknowledged); assertEquals(0, activated)
        } finally { worker.close(); view.capture = false; view.destroy() }
    }

    @Test fun acknowledgedFillCanOnlyPollPassivelyThenRetireBeforeOwnedActivationHandoff() {
        val view = Page(RuntimeEnvironment.getApplication()).apply { capture = true }
        val state = BraveTextFormState(); state.bind(view)
        val attention = mutableListOf<String>(); var activated = 0
        val worker = BraveTextFormSubmit(view, prompt, state, current = { true }, activated = { activated++; assertTrue(view.scheduled.isEmpty()) }, attention = { attention += it })
        try {
            view.poll(); view.result(0, row("ready_to_fill"))
            view.result(1, row("field_filled").put("roundsBefore", 0).put("userBubblesBefore", 0).put("fieldChars", prompt.length).put("fieldExact", true))
            assertTrue(state.fillAcknowledged); view.poll()
            assertEquals(BraveTextFormPolicy.discovery(prompt, false, state.documentMarker), view.scripts[2].first)
            // Even an unexpected unmarked/cleared-page readiness result cannot acquire a second fill.
            view.result(2, row("ready_to_fill")); assertEquals(3, view.scripts.size)
            view.poll(); assertEquals(BraveTextFormPolicy.discovery(prompt, false, state.documentMarker), view.scripts[3].first)
            val proof = row("blocked_prior_round").apply {
                for (key in listOf("rounds", "userBubbles", "exactQuestions", "nonemptyQuestions", "visibleQuestions")) put(key, 1)
                for (key in listOf("documentMarked", "uniqueOwnedRound", "activationPresent", "attachmentsAbsent")) put(key, true)
            }
            // An exact owned question can appear one frame before the site's activation controls.
            view.result(3, JSONObject(proof.toString()).put("activationPresent", false))
            assertFalse(state.activated); assertEquals(0, activated); assertTrue(attention.isEmpty())
            assertFalse(state.claimFill(view)); view.poll()
            assertEquals(BraveTextFormPolicy.discovery(prompt, false, state.documentMarker), view.scripts[4].first)
            view.result(4, proof)
            assertTrue(state.activated); assertEquals(1, activated); assertTrue(attention.isEmpty())
            assertTrue(view.scheduled.isEmpty()); assertEquals(5, view.scripts.size); assertFalse(state.claimFill(view))
            assertEquals(1, view.scripts.count { it.first == BraveTextFormPolicy.discovery(prompt, true, state.documentMarker) })
            view.result(4, proof); assertEquals(1, activated)
        } finally { worker.close(); view.capture = false; view.destroy() }
    }
    @Test fun contradictoryOrUnacknowledgedQuestionsCannotBecomeActivationWaits() {
        for (fault in listOf("document", "attachment", "question", "ownership", "multiple", "acknowledgement")) {
            val view = Page(RuntimeEnvironment.getApplication()).apply { capture = true }
            val state = BraveTextFormState(); state.bind(view)
            val attention = mutableListOf<String>(); var activated = 0
            val worker = BraveTextFormSubmit(view, prompt, state, current = { true }, activated = { activated++ }, attention = { attention += it })
            try {
                view.poll()
                if (fault != "acknowledgement") {
                    view.result(0, row("ready_to_fill"))
                    view.result(1, row("field_filled").put("roundsBefore", 0).put("userBubblesBefore", 0).put("fieldChars", prompt.length).put("fieldExact", true))
                    view.poll()
                }
                val proof = row("blocked_prior_round").apply {
                    for (key in listOf("rounds", "userBubbles", "exactQuestions", "nonemptyQuestions", "visibleQuestions")) put(key, 1)
                    for (key in listOf("documentMarked", "uniqueOwnedRound", "attachmentsAbsent")) put(key, true)
                    put("activationPresent", false)
                    when (fault) {
                        "document" -> put("documentMarked", false)
                        "attachment" -> put("attachmentsAbsent", false)
                        "question" -> put("exactQuestions", 0)
                        "ownership" -> put("uniqueOwnedRound", false)
                        "multiple" -> put("userBubbles", 2).put("nonemptyQuestions", 2).put("visibleQuestions", 2)
                    }
                }
                view.result(view.scripts.lastIndex, proof)
                assertEquals(fault, 1, attention.size); assertEquals(0, activated); assertFalse(state.activated)
                assertTrue(view.scheduled.isEmpty())
                assertEquals(if (fault == "acknowledgement") 0 else 1,
                    view.scripts.count { it.first == BraveTextFormPolicy.discovery(prompt, true, state.documentMarker) })
            } finally { worker.close(); view.capture = false; view.destroy() }
        }
    }

}
