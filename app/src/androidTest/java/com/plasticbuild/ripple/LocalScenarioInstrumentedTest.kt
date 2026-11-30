package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Opt-in actual JNI + three real Fast completions. The host owns the installed public pack. */
@RunWith(AndroidJUnit4::class)
class LocalScenarioInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun publicScenarioUsesThreeLocalPassesAndJoins() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit synthetic scenario acceptance required",
            arguments.getString("localScenarioFixture") == "synthetic")
        val app = instrumentation.targetContext
        val emulator = Build.HARDWARE in setOf("ranchu", "goldfish") &&
            "x86_64" in Build.SUPPORTED_ABIS && app.packageName == "com.plasticbuild.ripple" &&
            instrumentation.context.packageName == "com.plasticbuild.ripple.test"
        val phoneQa = Build.HARDWARE !in setOf("ranchu", "goldfish") &&
            "arm64-v8a" in Build.SUPPORTED_ABIS && app.packageName == "com.plasticbuild.ripple.qa58" &&
            instrumentation.context.packageName == "com.plasticbuild.ripple.qa58.test" &&
            arguments.getString("localScenarioPhoneFixture") == "qa58-explicit"
        assertTrue(BuildConfig.DEBUG && (emulator || phoneQa))
        assertNull("Host must already be offline; this fixture does not change radios",
            app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        assertFalse(ModelDownloadWork.hasWork())
        val actualPrefs = app.getSharedPreferences("circle_custom", 0)
        // userRequest persists this bookkeeping value. Require its pre-existing
        // explicit-resume state so the fixture never clears a saved user Stop.
        assertEquals("Resume explicitly before running this test", false, actualPrefs.all["local_ai_stopped"])
        val baseline = actualPrefs.all.toMap()
        val profile = LocalModelCatalog.balanced
        val files = requireNotNull(LocalModelManager.installedModel(app, profile.id)) {
            "Host must first verify and install the public Fast pair and its marker"
        }
        assertEquals(RustInferenceWorkerBackend.CPU, LocalInferencePreferences.backend(app))
        assertEquals(RustInferenceWorkerCache.DENSE, LocalInferencePreferences.cache(app))
        val prefix = "scenario-acceptance-" + UUID.randomUUID() + "-"
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                app.getSharedPreferences(prefix + name, mode)
            // ProviderRegistry sees only a nonexistent fixture-specific registry.
            // Installed model paths still use the real Application's noBackup root.
            override fun getNoBackupFilesDir() = File(app.noBackupFilesDir, prefix + "registry")
        }
        val started = SystemClock.elapsedRealtime()
        val passes = ArrayList<LocalModelExecution>()
        var ownerCurrent = true
        var bodyPassed = false
        var joined = false
        var freshNativeOwnerClosed = false
        var primary: Throwable? = null
        try {
        assertTrue(context.getSharedPreferences("circle_custom", 0).edit()
            .putString("local_ai_model_profile", profile.id).putBoolean("local_ai_automatic_model", false)
            .putBoolean("local_ai_fusion", false).putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true).commit())
        LocalScenarioSettings.setEnabled(context, true)
        LocalScenarioSettings.setThorough(context, false)
        LocalVisionRuntime.initialize(app)
        assertFalse(LocalVisionRuntime.paused.value)
            val report = withTimeout(105_000) {
                LocalScenarioTool.execute(context, ChatProvider.LOCAL,
                    LumoMessage("user", "Explore scenario: A library extends its Saturday hours. What might change?\nSources:\nThis is a fictional public library. Saturday opening increases by two hours."),
                    { ownerCurrent }, {}, { execution -> passes += execution })
            }
            assertEquals("Three actual model admissions, no router/helper pass", 3, passes.size)
            assertTrue(passes.all { it.name == profile.modelName && it.revision == profile.revision })
            assertTrue(report.startsWith("Scenario exploration \u00B7 generated on this device"))
            assertTrue(report.contains("hypothetical analysis, not a verified forecast"))
            assertTrue(report.contains("Source coverage: 1 of 1"))
            assertTrue(report.contains("No external sources were checked."))
            assertTrue(report.length > 300)
            // A fresh native owner proves the previous coordinator handle closed.
            val id = LocalScenarioNative.open("Another fictional scenario?", "", 2, 1, 4096)
            assertTrue(id > 0)
            freshNativeOwnerClosed = LocalScenarioNative.close(id) == 1
            assertTrue(freshNativeOwnerClosed)
            bodyPassed = true
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            ownerCurrent = false
            withContext(NonCancellable) {
                var cleanup: Throwable? = null
                try {
                    withTimeout(10_000) {
                        LocalVisionRuntime.withModelReleased(files.modelPath, files.projectorPath) { joined = true }
                    }
                    assertEquals(baseline, actualPrefs.all.toMap())
                    assertNull(app.getSystemService(ConnectivityManager::class.java).activeNetwork)
                    assertFalse(File(app.noBackupFilesDir, prefix + "registry").exists())
                } catch (failure: Throwable) { cleanup = failure }
                try {
                    assertTrue("Remove only this fixture's UUID-qualified preference file",
                        app.deleteSharedPreferences(prefix + "circle_custom"))
                } catch (failure: Throwable) {
                    val previous = cleanup
                    if (previous == null) cleanup = failure else previous.addSuppressed(failure)
                }
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("ripple58Scenario", JSONObject().put("case", "public_default_three_passes")
                        .put("syntheticOnly", true).put("bodyPassed", bodyPassed)
                        .put("modelPasses", passes.size).put("joinedRetirement", joined)
                        .put("freshNativeOwnerClosed", freshNativeOwnerClosed)
                        .put("elapsedMs", SystemClock.elapsedRealtime() - started)
                        .put("requiresJUnitAndHostStateEquality", true).toString())
                })
                cleanup?.let { failure ->
                    val original = primary
                    if (original != null) original.addSuppressed(failure) else throw failure
                }
            }
        }
    }
}
