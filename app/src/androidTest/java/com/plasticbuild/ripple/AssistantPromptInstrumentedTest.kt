package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.ViewInteraction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.withDecorView
import androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.hamcrest.Matcher
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.sameInstance
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Native glass editors, isolated preferences and no model/network/history operations. */
@RunWith(AndroidJUnit4::class)
class AssistantPromptInstrumentedTest {
    @get:Rule val host = ActivityScenarioRule(ComponentActivity::class.java)
    private lateinit var isolated: Context
    private lateinit var activity: ComponentActivity
    private lateinit var panel: AssistantPromptView
    private lateinit var scrollHost: ScrollView
    private val prefix = "prompt-ui-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()

    @Before fun prepare() {
        host.scenario.onActivity { current ->
            activity = current
            isolated = object : ContextWrapper(current) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                    synchronized(names) { names += name }
                    return current.getSharedPreferences(prefix + name, mode)
                }
            }
        }
    }
    @After fun cleanup() {
        synchronized(names) { names.toList() }.forEach { activity.deleteSharedPreferences(prefix + it) }
    }
    private fun show(scope: AssistantPromptContext) {
        host.scenario.onActivity { current ->
            scrollHost = ScrollView(current).apply {
                // The generic test Activity targets edge-to-edge Android. Production
                // settings already have safe drawing insets; reproduce those here.
                val spacing = (16 * resources.displayMetrics.density + .5f).toInt()
                setPadding(spacing, spacing, spacing, spacing)
                ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
                    val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                    view.setPadding(safe.left + spacing, safe.top + spacing, safe.right + spacing, safe.bottom + spacing)
                    insets
                }
                panel = AssistantPromptView(isolated, scope)
                addView(panel)
            }
            current.setContentView(scrollHost)
            ViewCompat.requestApplyInsets(scrollHost)
        }
        clickButton("${scope.title} ▾")
        // A completed Espresso touch is not proof it reached the app: a status
        // bar or activation overlay can consume a coordinate outside our host.
        panelView(withContentDescription("Collapse ${scope.title}"))
            .check(matches(withText("${scope.title} ▴")))
        awaitLayout(withContentDescription("${scope.title} instructions"))
    }
    private fun edit(scope: AssistantPromptContext, text: String) {
        val editor = withContentDescription("${scope.title} instructions")
        awaitLayout(editor)
        panelView(editor).perform(scrollTo(), replaceText(text), closeSoftKeyboard())
        clickButton("Save")
    }
    private fun clickButton(label: String) {
        awaitLayout(withText(label))
        panelView(withText(label)).perform(scrollTo(), click())
    }

    private fun panelView(matcher: Matcher<View>): ViewInteraction =
        onView(allOf(matcher, isDescendantOfA(sameInstance(panel))))
            .inRoot(withDecorView(sameInstance(activity.window.decorView)))

    /** Espresso drains the Looper, but expanding GONE children schedules a later
     * Choreographer traversal. Wait for that real measured frame before acting. */
    private fun awaitLayout(required: Matcher<View>) {
        val ready = CountDownLatch(1)
        var observer: ViewTreeObserver? = null
        var listener: ViewTreeObserver.OnPreDrawListener? = null
        var diagnostic = "No attached test host"
        fun descendants(view: View): List<View> = listOf(view) +
            if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
        fun laidOut(view: View): Boolean = view.visibility != View.VISIBLE ||
            view.isLaidOut && !view.isLayoutRequested && view.width > 0 && view.height > 0 &&
            (view !is ViewGroup || (0 until view.childCount).all { laidOut(view.getChildAt(it)) })
        fun targetReady(): Boolean {
            val matches = descendants(panel).filter { required.matches(it) }
            val targets = matches.joinToString { view ->
                val ancestors = generateSequence(view.parent) { it.parent }.filterIsInstance<View>()
                    .joinToString(" <- ") { "${it.javaClass.simpleName}[visibility=${it.visibility},${it.width}x${it.height}]" }
                val rect = Rect(); val visible = view.getGlobalVisibleRect(rect)
                "${view.javaClass.simpleName}[${(view as? TextView)?.text},shown=${view.isShown},attached=${view.isAttachedToWindow},${view.width}x${view.height},visible=$visible:$rect] <- $ancestors"
            }
            diagnostic = "Required $required; panelRootIsActivity=${panel.rootView === activity.window.decorView}; host=${scrollHost.width}x${scrollHost.height}; targets=$targets"
            return panel.isAttachedToWindow && panel.parent === scrollHost &&
                panel.rootView === activity.window.decorView && matches.size == 1 &&
                matches.single().isShown && laidOut(matches.single()) && laidOut(panel)
        }
        host.scenario.onActivity {
            if (targetReady()) ready.countDown()
            else {
                observer = panel.viewTreeObserver
                listener = ViewTreeObserver.OnPreDrawListener {
                    if (targetReady()) ready.countDown()
                    true
                }
                observer!!.addOnPreDrawListener(listener!!)
                scrollHost.requestLayout()
                scrollHost.postInvalidateOnAnimation()
            }
        }
        try {
            val completed = ready.await(5, TimeUnit.SECONDS)
            assertTrue("Prompt target must belong to the attached host and complete visible layout. $diagnostic", completed)
        }
        finally {
            host.scenario.onActivity {
                if (observer?.isAlive == true) listener?.let { observer!!.removeOnPreDrawListener(it) }
            }
        }
    }

    @Test fun glassEditorsSaveAndResetOnlyTheirChosenInstructionLayer() {
        show(AssistantPromptContext.GENERAL)
        edit(AssistantPromptContext.GENERAL, "Keep replies concise. Türkçe accents remain intact.")
        assertEquals("Keep replies concise. Türkçe accents remain intact.", AssistantPromptSettings.get(isolated, AssistantPromptContext.GENERAL))
        show(AssistantPromptContext.CHAT)
        edit(AssistantPromptContext.CHAT, "Ordinary app chat preferences.")
        val ordinary = AssistantPromptSettings.conversation(isolated, ChatProvider.LOCAL, true, false)
        assertTrue(ordinary.startsWith("Keep replies concise.")); assertTrue(ordinary.endsWith("Ordinary app chat preferences."))
        clickButton("Restore default")
        assertEquals(AssistantPromptSettings.default(AssistantPromptContext.CHAT), AssistantPromptSettings.get(isolated, AssistantPromptContext.CHAT))
        assertTrue(AssistantPromptSettings.get(isolated, AssistantPromptContext.GENERAL).startsWith("Keep replies concise."))
    }

    @Test fun localVoiceOverrideDoesNotAffectLumoMainChatOrScreenRecognition() {
        show(AssistantPromptContext.VOICE)
        clickButton("All assistants ▾")
        onView(withText("Local AI")).perform(click())
        edit(AssistantPromptContext.VOICE, "Use short spoken replies. VOICE_ONLY_MARKER")
        val local = AssistantPromptSettings.conversation(isolated, ChatProvider.LOCAL, true, true)
        assertTrue(local.contains("VOICE_ONLY_MARKER")); assertTrue(local.endsWith(AssistantVoicePolicy.PROMPT))
        assertTrue(local.contains("Ripple's speech engine creates the audio"))
        assertFalse(AssistantPromptSettings.conversation(isolated, ChatProvider.LOCAL, true, false).contains("VOICE_ONLY_MARKER"))
        assertFalse(AssistantPromptSettings.screen(isolated, ChatProvider.LOCAL, true, true).contains("VOICE_ONLY_MARKER"))
        assertFalse(AssistantPromptSettings.conversation(isolated, ChatProvider.LUMO, true, true).contains("VOICE_ONLY_MARKER"))
        clickButton("Restore default")
        assertFalse(AssistantPromptSettings.conversation(isolated, ChatProvider.LOCAL, true, true).contains("VOICE_ONLY_MARKER"))
        assertTrue(AssistantPromptSettings.conversation(isolated, ChatProvider.LOCAL, true, true).endsWith(AssistantVoicePolicy.PROMPT))
    }
}
