package com.plasticbuild.ripple

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.OverlayActivity
import com.plasticbuild.ripple.data.BitmapRepository
import com.plasticbuild.ripple.data.SnapshotStore
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Opt-in real power/lifecycle checks. Generated pixels only; no microphone, AI send or saved chat.
 * Uses UiAutomation's existing shell boundary instead of adding a UiAutomator dependency.
 * It never changes credentials, assistant role, accessibility service or the source app's settings.
 */
@RunWith(AndroidJUnit4::class)
class ScreenSessionLockInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val application = context.applicationContext as Application
    private val prefs get() = context.getSharedPreferences("circle_custom", 0)
    private val recovery = AtomicFile(File(context.cacheDir, "screen-session-lock-preference-recovery.json"))
    private val overrides: Map<String, Any> = linkedMapOf(
        AssistantPreferences.VOICE_KEY to false,
        AssistantPreferences.SPEAK_KEY to false,
        ChatRoutingSettings.LOCAL_ONLY_KEY to true,
        "processing_preference" to "local",
        "translation_processing_preference" to "local",
        "prepare_other_search_engines" to false,
        "lumo_background_enabled" to false,
        "snapshot_history_enabled" to false,
        "chat_history_saving" to false,
        InterfaceAnimations.KEY to false,
    )
    private val created = AtomicInteger()
    private val callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, state: Bundle?) {
            if (activity is OverlayActivity || activity is AssistantActivity) created.incrementAndGet()
        }
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
    private var prepared = false
    private var observing = false
    private var scenario: ActivityScenario<out Activity>? = null
    private var host: Activity? = null
    private var image: Bitmap? = null
    private var request: String? = null
    private var assistantUrl: String? = null
    private var sourcePackage: String? = null

    @Before fun isolateSyntheticSession() {
        assumeTrue("Pass -e screenSessionLock true to exercise real sleep/wake on the leased emulator",
            InstrumentationRegistry.getArguments().getString("screenSessionLock") == "true")
        restorePreferences() // Recover exact test keys after an earlier instrumentation process death.
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        assumeTrue("Start on an unlocked device; this test never changes lock credentials",
            context.getSystemService(PowerManager::class.java).isInteractive &&
                !keyguard.isDeviceSecure && !keyguard.isKeyguardSecure && !keyguard.isKeyguardLocked)
        assumeTrue("Do not replace a user's active screen capture or assistant invocation", onMain {
            !OverlayNavigation.captureOpen && BitmapRepository.getScreenshot() == null &&
                AssistantLaunchCapture.state.value.requestId.isEmpty()
        })
        val values = JSONObject()
        overrides.keys.forEach { key -> values.put(key, encode(prefs.all[key])) }
        val bytes = JSONObject().put("schema", 1).put("values", values).toString().toByteArray()
        val stream = recovery.startWrite()
        try { stream.write(bytes); recovery.finishWrite(stream) }
        catch (failure: Throwable) { recovery.failWrite(stream); throw failure }
        assertArrayEquals(bytes, recovery.openRead().use { it.readBytes() })
        prepared = true
        assertTrue(prefs.edit().apply { overrides.forEach { (key, value) -> putValue(this, key, value) } }.commit())
        onMain { application.registerActivityLifecycleCallbacks(callbacks); observing = true }
        val source = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        sourcePackage = source.resolveActivity(context.packageManager)?.packageName
        assertNotNull("Android Settings must be available as an unchanged source task", sourcePackage)
        context.startActivity(source)
        await(10_000, "Source Settings task is visible before capture") { foregroundPackage() == sourcePackage }
        image = Bitmap.createBitmap(96, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
    }

    @After fun restoreOnlyOwnedTestState() {
        if (!prepared) return
        try {
            try { wakeAndUnlock() } finally {
                scenario?.close()
                onMain {
                    request?.let(AssistantLaunchCapture::close)
                    if (BitmapRepository.getScreenshot() === image) BitmapRepository.clear()
                }
            }
        } finally {
            if (observing) onMain { application.unregisterActivityLifecycleCallbacks(callbacks) }
            restorePreferences()
            // OCR callbacks may still hold the small borrowed capture; never recycle beneath them.
            image = null
        }
    }

    @Test fun overlayClosesOnRealScreenOffAndWakeRestoresSourceWithoutOldCapture() {
        onMain {
            assertFalse(SnapshotStore.enabled(context))
            BitmapRepository.setScreenshot(requireNotNull(image)) // No context: never records a snapshot.
        }
        val owned = ActivityScenario.launch<OverlayActivity>(OverlayNavigation.intent(context))
        scenario = owned
        owned.onActivity { host = it }
        assertEquals(Lifecycle.State.RESUMED, owned.state)
        assertTrue(onMain { OverlayNavigation.captureOpen && OverlayActivity.visible })
        sleepCloseWake(owned)
        assertNull(onMain { BitmapRepository.getScreenshot() })
        assertFalse(onMain { OverlayActivity.visible })
    }

    @Test fun assistantClosesOnRealScreenOffAndWakeDoesNotRestoreItsConversationOrVoice() {
        onMain {
            assertFalse(SnapshotStore.enabled(context))
            request = AssistantLaunchCapture.begin()
            assertTrue(AssistantLaunchCapture.deliver(context, requireNotNull(request), image))
        }
        val owned = ActivityScenario.launch<AssistantActivity>(AssistantActivity.intent(context, requireNotNull(request)))
        scenario = owned
        owned.onActivity { host = it }
        await(15_000, "Synthetic local assistant opens without sending or recording audio") {
            onMain {
                assistantUrl = AssistantActivity::class.java.getDeclaredMethod("getChatUrl")
                    .apply { isAccessible = true }.invoke(requireNotNull(host)) as String?
                assistantUrl?.let(LumoSupport::conversation)?.let { !it.busy && it.messages.isEmpty() } == true
            }
        }
        sleepCloseWake(owned)
        assertEquals("", onMain { AssistantLaunchCapture.state.value.requestId })
        assertNull(onMain { assistantUrl?.let(LumoSupport::conversation) })
    }

    private fun sleepCloseWake(owned: ActivityScenario<out Activity>) {
        val before = created.get()
        shell("input keyevent KEYCODE_SLEEP")
        await(5_000, "Android display really becomes non-interactive") {
            !context.getSystemService(PowerManager::class.java).isInteractive
        }
        await(8_000, "Capture calls finish while the display is still off") { onMain { host?.isFinishing == true } }
        assertFalse(onMain { OverlayNavigation.captureOpen })
        wakeAndUnlock()
        await(10_000, "Wake destroys the old capture and returns to the original source task") {
            owned.state == Lifecycle.State.DESTROYED && foregroundPackage() == sourcePackage
        }
        // Allow late lifecycle/capture callbacks enough time to reveal an unwanted reopen.
        SystemClock.sleep(700)
        assertEquals("Wake must not create a replacement capture Activity", before, created.get())
        assertEquals(Lifecycle.State.DESTROYED, owned.state)
        assertEquals(sourcePackage, foregroundPackage())
        assertFalse(onMain { OverlayNavigation.captureOpen })
    }

    private fun wakeAndUnlock() {
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        await(5_000, "Restore the original unlocked, interactive test device") {
            context.getSystemService(PowerManager::class.java).isInteractive &&
                !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        }
    }
    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
    }
    private fun foregroundPackage(): String? = instrumentation.uiAutomation.rootInActiveWindow?.let {
        try { it.packageName?.toString() } finally { @Suppress("DEPRECATION") it.recycle() }
    }
    private fun await(timeout: Long, description: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
        assertTrue(description, condition())
    }
    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }
    private fun encode(value: Any?): JSONObject = JSONObject().apply {
        when (value) {
            null -> put("type", "absent")
            is Boolean -> put("type", "boolean").put("value", value)
            is String -> put("type", "string").put("value", value)
            is Int -> put("type", "int").put("value", value)
            is Long -> put("type", "long").put("value", value)
            is Float -> put("type", "float").put("value", value.toDouble())
            else -> throw AssertionError("Unexpected preference type; no override applied")
        }
    }
    private fun putValue(edit: SharedPreferences.Editor, key: String, value: Any?) {
        when (value) {
            null -> edit.remove(key)
            is Boolean -> edit.putBoolean(key, value)
            is String -> edit.putString(key, value)
            is Int -> edit.putInt(key, value)
            is Long -> edit.putLong(key, value)
            is Float -> edit.putFloat(key, value)
            else -> throw AssertionError("Unsupported preference type")
        }
    }
    private fun restorePreferences() {
        if (!recovery.baseFile.exists() && !File(recovery.baseFile.path + ".bak").exists()) return
        val document = recovery.openRead().use {
            assertTrue("Keep an unexpectedly large recovery record for inspection", it.channel.size() <= 16_384)
            JSONObject(it.readBytes().toString(Charsets.UTF_8))
        }
        assertEquals(1, document.getInt("schema"))
        val values = document.getJSONObject("values")
        assertEquals(overrides.keys, values.keys().asSequence().toSet())
        val edit = prefs.edit()
        values.keys().forEach { key ->
            val entry = values.getJSONObject(key)
            putValue(edit, key, when (entry.getString("type")) {
                "absent" -> null
                "boolean" -> entry.getBoolean("value")
                "string" -> entry.getString("value")
                "int" -> entry.getInt("value")
                "long" -> entry.getLong("value")
                "float" -> entry.getDouble("value").toFloat()
                else -> throw AssertionError("Invalid preference recovery type; keep record")
            })
        }
        assertTrue("Restore only test keys before removing their recovery record", edit.commit())
        recovery.delete()
    }
}
