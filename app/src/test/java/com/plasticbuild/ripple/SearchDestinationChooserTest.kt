package com.plasticbuild.ripple

import android.app.Activity
import android.app.Dialog
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import com.plasticbuild.ripple.data.BitmapRepository
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SearchDestinationChooserTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val host = Robolectric.buildActivity(Activity::class.java).setup()
    private val lock get() = shadowOf(app.getSystemService(KeyguardManager::class.java))
    private val selection = "  árbol 42\n二行目\t٠٢  "
    private val sent = mutableListOf<Pair<String, String>>()
    private var navigations = 0
    private val dialogs = mutableListOf<Dialog>()
    private val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
    private fun recorder() = object : SearchBridge.Target {
        override fun open(url: String, engine: String) = error("No website should be loaded")
        override fun openText(text: String, engine: String, quietContext: String?): Boolean {
            sent += engine to text
            return true
        }
    }
    private val target = recorder()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Before fun setup() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        EngineSupport.NAMES.forEach { EngineSupport.setEnabled(app, it, true) }
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        lock.setIsDeviceLocked(false); lock.setKeyguardLocked(false)
        BitmapRepository.setScreenshot(bitmap, app)
        SearchBridge.register(target)
    }
    @After fun finish() {
        dialogs.forEach { it.dismiss() }
        SearchBridge.unregister(target)
        BitmapRepository.clear(); bitmap.recycle()
        lock.setIsDeviceLocked(false); lock.setKeyguardLocked(false)
        host.pause().stop().destroy(); idle()
    }

    private fun open(): Dialog {
        SearchSupport.open(host.get(), selection, Runnable { navigations++ })
        idle()
        return requireNotNull(ShadowDialog.getLatestDialog()).also {
            assertTrue(it.isShowing); dialogs += it
        }
    }

    private fun View.tree(): Sequence<View> = sequence {
        yield(this@tree)
        if (this@tree is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).tree())
    }

    private fun Dialog.buttons() = window!!.decorView.tree().filterIsInstance<Button>()
        .filter { it !is CloseButton && it.text.isNotEmpty() }.toList()
    private fun Dialog.localButton() = buttons().single { it.text.toString() == "Local AI" }

    @Test fun foregroundHostLeavingRetiresTheChooserAndItsCallback() {
        val ui = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup()
        try {
            SearchSupport.open(ui.get(), selection, Runnable { navigations++ })
            idle()
            val dialog = requireNotNull(ShadowDialog.getLatestDialog()).also(dialogs::add)
            val old = dialog.localButton()
            ui.pause().stop(); idle()
            assertFalse(dialog.isShowing)
            old.performClick()
            assertEquals(0, navigations)
            assertTrue(sent.isEmpty())
        } finally { ui.destroy() }
    }
    @Test fun closingTheSourcePanelOrChangingPrivacyRejectsPendingSelection() {
        var current = true
        SearchSupport.open(host.get(), selection, null, Runnable { navigations++ }) { current }
        idle()
        val dialog = requireNotNull(ShadowDialog.getLatestDialog()).also(dialogs::add)
        current = false
        dialog.localButton().performClick()
        val next = open()
        BitmapRepository.setGhost(bitmap, true)
        next.localButton().performClick()
        assertEquals(0, navigations)
        assertTrue(sent.isEmpty())
    }
    @Test fun disablingADestinationDoesNotDiscardTheSourceSelection() {
        val chooser = open()
        val lumo = chooser.buttons().single { it.text.toString() == SearchSupport.destinationLabel(app, "Lumo") }
        assertTrue(EngineSupport.setEnabled(app,"Lumo",false))
        lumo.performClick()
        assertTrue(sent.isEmpty()); assertEquals(0, navigations)
    }
    @Test fun ghostBridgeForwardsOnlyTheExactSelectionAndMarksTheTranslateHandoff() {
        val privateOwner = object : SearchBridge.Target {
            override fun ghostSelection() = true
            override fun open(url: String, engine: String) = error("unexpected URL")
            override fun openText(text: String, engine: String, quietContext: String?): Boolean {
                assertNull(quietContext)
                sent += engine to text
                return true
            }
        }
        SearchBridge.register(privateOwner)
        try {
            SearchSupport.open(host.get(), selection, "unselected synthetic context", null)
            idle()
            val dialog = requireNotNull(ShadowDialog.getLatestDialog()).also(dialogs::add)
            assertEquals(2,dialog.buttons().size)
            dialog.localButton().performClick()
            assertEquals(listOf("Local AI" to selection), sent)
            val intent = ScreenTranslator.translationIntent(host.get())
            assertTrue(intent.getBooleanExtra("ghost_selection", false))
            assertNull(intent.getStringExtra("cached_text_context"))
        } finally { SearchBridge.unregister(privateOwner) }
    }
    @Test fun privateResultsRefusePublicDestinationsAndLockedLaunches() {
        TextSearchResultsActivity.openGhost(host.get(), selection, "Google")
        assertNull(shadowOf(host.get()).nextStartedActivity)
        lock.setIsDeviceLocked(true)
        TextSearchResultsActivity.openGhost(host.get(), selection, "Local AI")
        assertNull(shadowOf(host.get()).nextStartedActivity)
    }
    @Test fun closingSourceCannotRedirectToAReplacementTarget() {
        val next = recorder()
        try {
            SearchSupport.open(host.get(), selection, Runnable { SearchBridge.register(next) })
            idle()
            val dialog = requireNotNull(ShadowDialog.getLatestDialog()).also(dialogs::add)
            dialog.localButton().performClick()
            assertTrue(sent.isEmpty())
        } finally { SearchBridge.unregister(next) }
    }

    @Test fun rapidDoubleClickDispatchesOnlyOneExactSelection() {
        val button = open().localButton()
        button.performClick(); button.performClick()
        assertEquals(listOf("Local AI" to selection), sent)
        assertEquals(1, navigations)
    }
    @Test fun staleActionAfterDismissCannotSendOrCloseTheSource() {
        val dialog = open()
        val button = dialog.localButton()
        dialog.dismiss(); button.performClick()
        assertTrue(sent.isEmpty()); assertEquals(0, navigations)
    }
    @Test fun replacingCaptureEvenWithSameBitmapRejectsTheOldChooser() {
        val button = open().localButton()
        BitmapRepository.clear()
        BitmapRepository.setScreenshot(bitmap, app)
        button.performClick()
        assertTrue(sent.isEmpty()); assertEquals(0, navigations)
    }
    @Test fun changingTargetCannotForwardAnOldSelectionToTheNewChat() {
        val button = open().localButton()
        val replacement = recorder()
        SearchBridge.register(replacement)
        try { button.performClick() } finally { SearchBridge.unregister(replacement) }
        assertTrue(sent.isEmpty()); assertEquals(0, navigations)
    }
    @Test fun lockBeforeBroadcastBlocksDelayedButton() {
        val button = open().localButton()
        lock.setKeyguardLocked(true); button.performClick()
        assertTrue(sent.isEmpty()); assertEquals(0, navigations)
    }
    @Test fun screenOffRetiresChooserEvenAfterUnlock() {
        val dialog = open()
        val button = dialog.localButton()
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); idle()
        app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT)); idle()
        assertFalse(dialog.isShowing)
        button.performClick()
        assertTrue(sent.isEmpty()); assertEquals(0, navigations)
    }
    @Test fun previousPrepareChoiceCannotBecomeASendWhenLocalOnlyIsDisabled() {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        prefs.edit().putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true).commit()
        val button = open().buttons().single { it.text.toString() == "Prepare for Lumo" }
        prefs.edit().putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, false).commit()
        button.performClick()
        assertTrue(sent.isEmpty()); assertEquals(0, navigations)
    }
    @Test fun shortWindowKeepsCloseVisibleAndLastEngineReachable() {
        val dialog = open()
        val buttons = dialog.buttons()
        assertTrue(buttons.size >= 5)
        val viewport = dialog.window!!.decorView.tree().filterIsInstance<ScrollView>().firstOrNull()
        assertNotNull("missing scrolling destination list", viewport)
        val panel = viewport!!.parent as LinearLayout
        fun dp(n: Int) = (n * app.resources.displayMetrics.density).toInt()
        panel.measure(View.MeasureSpec.makeMeasureSpec(dp(300), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dp(230), View.MeasureSpec.AT_MOST))
        panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
        val close = panel.tree().filterIsInstance<CloseButton>().single()
        assertTrue(close.height >= dp(48))
        assertTrue(viewport.height > 0 && viewport.bottom <= dp(230))
        assertTrue(viewport.getChildAt(0).height > viewport.height)
        assertTrue(buttons.all { it.height >= dp(48) })
        viewport.scrollTo(0, viewport.getChildAt(0).height)
        assertTrue(viewport.scrollY > 0)
        assertTrue(buttons.last().bottom <= viewport.height + viewport.scrollY)
        buttons.last().performClick()
        assertEquals(listOf(SearchSupport.destinations(app).last() to selection), sent)
    }
    @Test fun temporaryGhostCaptureCannotExposeExternalEnginesWhenTranslateCoversTheOwner() {
        SearchBridge.unregister(target)
        BitmapRepository.setGhost(bitmap, true)
        val dialog = open()
        assertEquals(setOf("Local AI", SearchSupport.destinationLabel(app, "Lumo")),
            dialog.buttons().map { it.text.toString() }.toSet())
        dialog.localButton().performClick()
        val intent = shadowOf(host.get()).nextStartedActivity
        assertEquals(TextSearchResultsActivity::class.java.name, intent.component?.className)
        assertTrue(intent.getBooleanExtra("ghost_selection", false))
        assertEquals(selection, intent.getStringExtra("selected_text"))
        assertNull(intent.getStringExtra("cached_text_context"))
        assertFalse(GhostPreferences.keepOn(app))
    }
}
