package com.plasticbuild.ripple

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Application
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.data.BitmapRepository
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/** One opted-in, offline synthetic editor → actual framework TileService case. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class TileImeHandoffInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val application get() = app.applicationContext as Application
    private val automation get() = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val args get() = InstrumentationRegistry.getArguments()
    private val rows = JSONArray()
    private val images = JSONArray()
    private var source: ActivityScenario<ComponentActivity>? = null
    private var editor: EditText? = null
    private var sourceActivity: ComponentActivity? = null
    private var overlay: OverlayActivity? = null
    private var preview: View? = null
    private var observing = false
    private var secureSaved = false
    private var savedEnabled: String? = null
    private var savedServices: String? = null
    private var fixture: File? = null
    private var token = ""
    private var passed = false
    private var rowOverflow = false
    private var sourceVisibleAtDispatch = false
    private var systemImeAtDispatch = false
    @Volatile private var triggerCreated = false
    @Volatile private var coverDrawn = false
    @Volatile private var detached = false
    @Volatile private var uncoveredDraw = false
    @Volatile private var violation: String? = null
    private val detachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) {
            if (view !== preview || detached) return
            detached = true
            val activity = overlay
            record("cover-detached", activity?.window?.decorView)
            val insets = activity?.window?.decorView?.let(ViewCompat::getRootWindowInsets)
            if (activity == null || activity.isFinishing || activity.isDestroyed || !coverDrawn ||
                insets == null || insets.isVisible(WindowInsetsCompat.Type.ime()) ||
                insets.getInsets(WindowInsetsCompat.Type.ime()).bottom != 0) {
                violation = "The actual native cover detached before a known hidden live overlay IME boundary."
            }
        }
    }
    private val previewDraw = ViewTreeObserver.OnDrawListener { coverDrawn = true }
    private val overlayDraw = ViewTreeObserver.OnDrawListener {
        val activity = overlay ?: return@OnDrawListener
        record("overlay-draw", activity.window.decorView)
        if (detached && !uncoveredDraw) {
            uncoveredDraw = true
            val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
            if (insets == null || insets.isVisible(WindowInsetsCompat.Type.ime()) ||
                insets.getInsets(WindowInsetsCompat.Type.ime()).bottom != 0) {
                violation = "First observed uncovered live overlay draw did not have known hidden IME insets."
            }
        }
    }
    private val callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, state: Bundle?) {
            if (activity is TileTriggerActivity) triggerCreated = true
            if (activity !is OverlayActivity) return
            overlay = activity
            try {
            val service = RippleAccessibilityService.instance
            val launch = service?.let { field(it, "launchCapturePreview") }
            val held = service?.let { field(it, "heldPreview") }
            val bitmap = service?.let { field(it, "launchCaptureBitmap") }
            val view = held?.let { field(it, "view") as? View }
            if (launch == null || launch !== held || bitmap == null || bitmap !== BitmapRepository.getScreenshot() ||
                view == null || !view.isAttachedToWindow) {
                violation = "No exact bitmap-bound native launch cover was observable at Overlay creation."
                return
            }
            preview = view
            coverDrawn = field(view, "firstDraw") == false
            view.addOnAttachStateChangeListener(detachListener)
            view.viewTreeObserver.addOnDrawListener(previewDraw)
            activity.window.decorView.viewTreeObserver.addOnDrawListener(overlayDraw)
            record("overlay-created-covered", activity.window.decorView)
            } catch (failure: Exception) {
                violation = "Native cover observer failed: ${failure.javaClass.simpleName}"
            }
        }
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    @Test fun realTileFromVisibleSyntheticEditorKeepsCoverUntilImeSettles() {
        assertEquals("Explicit leased synthetic fixture opt-in required", "true", args.getString("tileImeSynthetic"))
        assertEquals("Synthetic emulator required", "1", shell("getprop ro.kernel.qemu").trim())
        assertTrue("Offline IPv4/IPv6 routes required", shell("ip route").isBlank() && shell("ip -6 route").isBlank())
        assertTrue("Host must enable Ghost before any synthetic screen", app.getSharedPreferences("circle_custom", 0).getBoolean("keep_ghost_mode_on", false))
        assertTrue("Primary case requires real enabled animations", listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale").all {
            Settings.Global.getFloat(app.contentResolver, it, 1f) > 0f
        })
        token = requireNotNull(args.getString("evidenceToken"))
        assertTrue(token.matches(Regex("[a-f0-9]{32}")))
        fixture = File(app.filesDir, "tile-ime-$token").also { assertFalse("Fresh private fixture required", it.exists()); assertTrue(it.mkdir()) }
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        savedEnabled = shell("settings get secure accessibility_enabled").trim()
        savedServices = shell("settings get secure enabled_accessibility_services").trim()
        assertEquals("No unrelated accessibility service may be interrupted", "${app.packageName}/${RippleAccessibilityService::class.java.name}", savedServices)
        secureSaved = true
        // am instrument replaces the previous app process. Rebind inside this
        // process, as the existing ActivationNavigation fixture does.
        shell("settings put secure accessibility_enabled 0")
        shell("settings delete secure enabled_accessibility_services")
        await(5_000, "old service unbound") { onMain { RippleAccessibilityService.instance == null } }
        shell("settings put secure enabled_accessibility_services ${app.packageName}/${RippleAccessibilityService::class.java.name}")
        shell("settings put secure accessibility_enabled 1")
        await(10_000, "actual service bound") { onMain { RippleAccessibilityService.instance?.activationManager() != null } }
        assertTrue(onMain { !OverlayNavigation.captureOpen && BitmapRepository.getScreenshot() == null })
        onMain { application.registerActivityLifecycleCallbacks(callbacks); observing = true; RippleAccessibilityService.setSettingsVisible(application, false) }
        // Prime SystemUI listening BEFORE opening the keyboard. No shade or HOME
        // command occurs between the final visible-IME witness and Tile dispatch.
        shell("cmd statusbar expand-settings")
        await(10_000, "registered active Tile") {
            val dump = shell("dumpsys activity service com.android.systemui/.SystemUIService QSTileHost")
            val tiles = Regex("""(?m)^[ \t]*CustomTile:[^\r\n]*QSTile\${'$'}State\[spec=custom\(com\.plasticbuild\.ripple/(?:\.RippleTileService|com\.plasticbuild\.ripple\.RippleTileService)\),[^\r\n]*""").findAll(dump).toList()
            Regex("""(?m)^[ \t]*User:[ \t]*0[ \t]*\r?$""").findAll(dump).count() == 1 &&
                tiles.size == 1 && tiles[0].value.contains(Regex(""",state=2(?:,|\])""")) &&
                tiles[0].value.contains(Regex(""",disabledByPolicy=false(?:,|\])"""))
        }
        shell("cmd statusbar collapse")
        source = ActivityScenario.launch<ComponentActivity>(Intent(app, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
        source!!.onActivity { activity ->
            sourceActivity = activity
            WindowCompat.setDecorFitsSystemWindows(activity.window, true)
            activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            val root = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE)
                addView(TextView(activity).apply { text = "SYNTHETIC TILE / IME HANDOFF"; textSize = 22f; setTextColor(Color.BLACK) })
            }
            editor = EditText(activity).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                setText("Synthetic keyboard fixture"); setTextColor(Color.BLACK)
            }
            root.addView(editor, LinearLayout.LayoutParams(-1, -2)); activity.setContentView(root)
            editor!!.requestFocus()
            activity.window.decorView.post { WindowCompat.getInsetsController(activity.window, activity.window.decorView).show(WindowInsetsCompat.Type.ime()) }
        }
        await(8_000, "source native and system keyboard visible") {
            onMain { visibleIme(sourceActivity?.window?.decorView) } && systemImeVisible()
        }
        saveScreen("00-source-ime")
        systemImeAtDispatch = systemImeVisible()
        sourceVisibleAtDispatch = onMain { record("source-before-dispatch", sourceActivity?.window?.decorView); visibleIme(sourceActivity?.window?.decorView) }
        assertTrue(sourceVisibleAtDispatch && systemImeAtDispatch)
        shell("cmd statusbar click-tile ${app.packageName}/.RippleTileService")
        val started = SystemClock.uptimeMillis()
        var samples = 0
        while ((!uncoveredDraw || samples < 4) && SystemClock.uptimeMillis() - started < 20_000 && samples < 24) {
            saveScreen("%02d-transition".format(java.util.Locale.ROOT, ++samples))
            if (violation != null) break
            SystemClock.sleep(25)
        }
        await((20_000 - (SystemClock.uptimeMillis() - started)).coerceAtLeast(1), "owned live toolbar uncovered") { uncoveredDraw || violation != null }
        assertNull(violation)
        assertTrue("Real TileTriggerActivity path required", triggerCreated)
        assertTrue("Native cover must paint and detach", coverDrawn && detached)
        assertTrue("First observed uncovered draw required", uncoveredDraw)
        assertFalse("Numeric trace overflow invalidates boundary qualification", rowOverflow)
        await(2_000, "settled system IME window absent") { !systemImeVisible() }
        val close = awaitCloseBounds()
        physicalTap(close)
        await(8_000, "physical Close retires capture") { onMain { overlay?.isFinishing == true || !OverlayActivity.visible } }
        passed = true
    }

    @After fun closeOwnedFixtureAndReport() {
        val cleanup = JSONArray()
        fun clean(action: () -> Unit) { try { action() } catch (failure: Throwable) { cleanup.put(failure.javaClass.simpleName + ": " + failure.message.orEmpty().take(160)) } }
        clean { onMain {
            preview?.removeOnAttachStateChangeListener(detachListener)
            preview?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnDrawListener(previewDraw)
            overlay?.window?.decorView?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnDrawListener(overlayDraw)
            overlay?.finish()
            if (observing) { application.unregisterActivityLifecycleCallbacks(callbacks); observing = false }
        } }
        clean { source?.close(); source = null }
        if (secureSaved) clean {
            listOf("enabled_accessibility_services" to savedServices, "accessibility_enabled" to savedEnabled).forEach { (key, value) ->
                if (value == null || value == "null") shell("settings delete secure $key")
                else {
                    require((key == "enabled_accessibility_services" &&
                        value == "${app.packageName}/${RippleAccessibilityService::class.java.name}") ||
                        (key == "accessibility_enabled" && value in listOf("0", "1")))
                    // UiAutomation uses Runtime.exec(String), not a quoting shell.
                    // Only the closed, whitespace-free values above are admitted.
                    shell("settings put secure $key $value")
                }
                assertEquals(value, shell("settings get secure $key").trim())
            }
        }
        val result = JSONObject().put("schema", 1).put("evidenceToken", token)
            .put("passed", passed && cleanup.length() == 0).put("nativeBoundaryPassed", passed)
            .put("sourceImeVisibleAtDispatch", sourceVisibleAtDispatch).put("systemImeAtDispatch", systemImeAtDispatch)
            .put("actualTileTrigger", triggerCreated).put("coverDrawn", coverDrawn).put("coverDetached", detached)
            .put("firstUncoveredNativeDrawObserved", uncoveredDraw).put("numericOverflow", rowOverflow)
            .put("violation", violation ?: JSONObject.NULL).put("rows", rows).put("images", images).put("cleanupFailures", cleanup)
            .put("sampledCompositorEvidenceOnly", true).put("physicalFirstDisplayFrameProved", false)
            .put("noHomeShadeOrExplicitHideBetweenVisibleWitnessAndDispatch", true)
        fixture?.let { File(it, "result.json").writeText(result.toString(), Charsets.UTF_8) }
        instrumentation.sendStatus(0, Bundle().apply { putString("tileImeResult", result.toString()) })
        assertEquals("Every owned test observer/window/secure restoration must retire", 0, cleanup.length())
    }

    private fun visibleIme(view: View?): Boolean = view?.let { ViewCompat.getRootWindowInsets(it) }?.let {
        it.isVisible(WindowInsetsCompat.Type.ime()) && it.getInsets(WindowInsetsCompat.Type.ime()).bottom > 0
    } == true
    private fun systemImeVisible(): Boolean = automation.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    private fun record(phase: String, view: View?) {
        if (rows.length() >= 256) { rowOverflow = true; return }
        val insets = view?.let(ViewCompat::getRootWindowInsets)
        rows.put(JSONObject().put("tUptimeMs", SystemClock.uptimeMillis()).put("phase", phase)
            .put("insetsKnown", insets != null).put("imeVisible", insets?.isVisible(WindowInsetsCompat.Type.ime()) ?: JSONObject.NULL)
            .put("imeBottom", insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: JSONObject.NULL)
            .put("focus", view?.hasWindowFocus() == true).put("coverAttached", preview?.isAttachedToWindow == true))
    }
    private fun saveScreen(name: String) {
        val before = onMain { preview?.isAttachedToWindow == true }
        val bitmap = requireNotNull(automation.takeScreenshot()) { "Actual synthetic screen capture unavailable" }
        try {
            val file = File(requireNotNull(fixture), "$name.png")
            assertFalse(file.exists()); file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            images.put(JSONObject().put("name", file.name).put("bytes", file.length()).put("sha256", sha(file))
                .put("tUptimeMs", SystemClock.uptimeMillis()).put("coverAttachedBefore", before)
                .put("coverAttachedAfter", onMain { preview?.isAttachedToWindow == true }))
        } finally { bitmap.recycle() }
    }
    private fun awaitCloseBounds(): Rect {
        var found: Rect? = null
        await(8_000, "actual enabled Close control") {
            fun visit(node: AccessibilityNodeInfo) {
                try {
                    if (node.packageName?.toString() == app.packageName && node.contentDescription?.toString() == "Close" && node.isEnabled && node.isVisibleToUser) {
                        found = Rect().also(node::getBoundsInScreen)
                    }
                    for (index in 0 until node.childCount) node.getChild(index)?.let(::visit)
                } finally { @Suppress("DEPRECATION") node.recycle() }
            }
            automation.rootInActiveWindow?.let(::visit)
            found?.let { it.width() > 0 && it.height() > 0 } == true
        }
        return requireNotNull(found)
    }
    private fun physicalTap(bounds: Rect) {
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
    }
    private fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name).also { it.isAccessible = true }.get(owner)
    private fun sha(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.bufferedReader().readText() }
    private fun await(timeoutMs: Long, reason: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        do { if (condition()) return; SystemClock.sleep(25) } while (SystemClock.uptimeMillis() < deadline)
        fail("Timed out: $reason")
    }
    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }
}
