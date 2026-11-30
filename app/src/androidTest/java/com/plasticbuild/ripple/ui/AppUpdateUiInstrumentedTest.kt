package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.AppUpdateAsset
import com.plasticbuild.ripple.AppUpdateConnector
import com.plasticbuild.ripple.AppUpdatePolicy
import com.plasticbuild.ripple.AppUpdateRelease
import com.plasticbuild.ripple.AppUpdateState
import com.plasticbuild.ripple.AppUpdates
import com.plasticbuild.ripple.BuildConfig
import com.plasticbuild.ripple.DeviceConnectivity
import com.plasticbuild.ripple.RippleReleaseNotes
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.IOException
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.net.URL
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * QA59-only UI test for the launch update prompt. The prompt state is injected directly; the launch check is
 * pre-marked as done, automatic checks are off in isolated preferences, and the connector refuses every URL.
 * Nothing reaches the network, a browser, Android's install-permission page or PackageInstaller.
 */
@RunWith(AndroidJUnit4::class)
class AppUpdateUiInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val prefix = "app-update-ui-${UUID.randomUUID()}-"
    private lateinit var isolated: Context
    private lateinit var files: File
    private val mounted = mutableStateOf(true)
    private val ghost = mutableStateOf(false)
    private val requested: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val release = AppUpdateRelease(9001, "build60-vc${BuildConfig.VERSION_CODE + 1}", "Ripple synthetic test release",
        "https://github.com/PlasticBuild/Ripple-AI/releases/tag/build60-vc${BuildConfig.VERSION_CODE + 1}", BuildConfig.VERSION_CODE + 1L,
        AppUpdateAsset("Ripple-build60-vc${BuildConfig.VERSION_CODE + 1}.apk",
            "https://github.com/PlasticBuild/Ripple-AI/releases/download/build60-vc${BuildConfig.VERSION_CODE + 1}/Ripple-build60-vc${BuildConfig.VERSION_CODE + 1}.apk",
            1000L, null))

    // Process-wide updater globals owned by this test and restored afterwards.
    private lateinit var savedState: AppUpdateState
    private lateinit var savedConnector: AppUpdateConnector
    private var savedLaunchChecked = false
    private var savedGhost = false
    private var savedNetworkJob = false
    private var savedJob: Job? = null

    private fun field(name: String): Field = AppUpdates::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun owner(field: Field): Any? = if (Modifier.isStatic(field.modifiers)) null else AppUpdates
    private fun get(name: String): Any? = field(name).let { it.get(owner(it)) }
    private fun set(name: String, value: Any?) { field(name).let { it.set(owner(it), value) } }
    @Suppress("UNCHECKED_CAST")
    private val stateFlow get() = get("mutable") as MutableStateFlow<AppUpdateState>
    private fun prompt() = compose.onAllNodesWithTag("app-update-prompt").fetchSemanticsNodes()

    @Before fun prepare() {
        val host = compose.activity
        assertEquals("Run only against the QA59 test package", "com.plasticbuild.ripple.qa59", host.packageName)
        assertTrue(BuildConfig.DEBUG)
        files = File(host.cacheDir, "${prefix}files").apply { assertTrue(mkdirs()) }
        isolated = object : ContextWrapper(host) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = host.getSharedPreferences(prefix + name, mode)
            override fun getNoBackupFilesDir(): File = files
        }
        savedState = stateFlow.value
        savedConnector = AppUpdates.connector
        savedLaunchChecked = (get("launchChecked") as AtomicBoolean).get()
        savedGhost = get("ghostActive") as Boolean
        savedNetworkJob = get("networkJob") as Boolean
        savedJob = get("job") as Job?
        assertNotEquals("Another updater job is running; refuse to interfere", true, savedJob?.isActive)
        // No launch check, no automatic check, no What's new in front of the prompt, Ghost off for this test.
        (get("launchChecked") as AtomicBoolean).set(true)
        set("ghostActive", false)
        AppUpdates.setAutomaticChecks(isolated, false)
        RippleReleaseNotes.acknowledge(RippleReleaseNotes.preferences(isolated), BuildConfig.VERSION_CODE)
        AppUpdates.connector = AppUpdateConnector { url: URL ->
            requested += url.toString()
            throw IOException("Synthetic test connector: no network")
        }
        stateFlow.value = AppUpdateState.Available(release, prompt = true)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                MaterialTheme { if (mounted.value) AppUpdatePrompt(enabled = true, ghost = ghost.value) }
            }
        }
    }

    @After fun cleanup() {
        if (!::savedConnector.isInitialized) return // The QA59 guard refused before any global was touched.
        compose.runOnIdle { mounted.value = false }
        compose.waitForIdle()
        // Our own download job (if any) has finished before globals are restored.
        compose.waitUntil(10_000) { (get("job") as Job?)?.isActive != true }
        AppUpdates.connector = savedConnector
        (get("launchChecked") as AtomicBoolean).set(savedLaunchChecked)
        set("ghostActive", savedGhost)
        set("networkJob", savedNetworkJob)
        set("job", savedJob)
        stateFlow.value = savedState
        listOf("circle_custom", "app_prefs").forEach { compose.activity.deleteSharedPreferences(prefix + it) }
        files.deleteRecursively()
    }

    @Test fun availableOffersUpdateAndLaterThenLaterPersistsTheCooldownAndHidesThePrompt() {
        compose.waitUntil(10_000) { prompt().isNotEmpty() }
        compose.onNodeWithText("Ripple update available").assertIsDisplayed()
        compose.onNodeWithText("Update").assertIsDisplayed().assertIsEnabled()
        val before = System.currentTimeMillis()
        compose.onNodeWithText("Later").assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { prompt().isEmpty() }
        assertEquals(AppUpdateState.Available(release, prompt = false), stateFlow.value)
        val preferences = isolated.getSharedPreferences("circle_custom", 0)
        val deferredVersion = preferences.getLong("app_update_deferred_version", 0L)
        val deferredUntil = preferences.getLong("app_update_deferred_until", 0L)
        assertEquals(release.versionCode, deferredVersion)
        assertTrue(deferredUntil >= before + AppUpdatePolicy.LATER_COOLDOWN_MS)
        assertFalse(AppUpdatePolicy.shouldPrompt(release, deferredVersion, deferredUntil, System.currentTimeMillis()))
        // Recreating the host does not bring the answered prompt back.
        compose.runOnIdle { mounted.value = false }
        compose.waitForIdle()
        compose.runOnIdle { mounted.value = true }
        compose.waitForIdle()
        assertTrue(prompt().isEmpty())
        assertTrue("Later must not touch the network", requested.isEmpty())
    }

    @Test fun enteringGhostHidesAndWithdrawsTheUnansweredPrompt() {
        compose.waitUntil(10_000) { prompt().isNotEmpty() }
        compose.runOnIdle { ghost.value = true }
        compose.waitUntil(10_000) { prompt().isEmpty() }
        compose.waitUntil(10_000) { stateFlow.value == AppUpdateState.Available(release, prompt = false) }
        // Leaving Ghost does not resurrect a withdrawn prompt.
        compose.runOnIdle { ghost.value = false }
        compose.waitForIdle()
        assertTrue(prompt().isEmpty())
        assertTrue("Ghost must not touch the network", requested.isEmpty())
    }

    @Test fun updateUsesOnlyTheInAppDownloaderNeverABrowserOrInstaller() {
        compose.waitUntil(10_000) { prompt().isNotEmpty() }
        val online = DeviceConnectivity.read(isolated).internet == true
        compose.onNodeWithText("Update").performClick()
        compose.waitUntil(10_000) { stateFlow.value is AppUpdateState.Failed }
        val failed = stateFlow.value as AppUpdateState.Failed
        assertEquals(release, failed.release)
        if (online) {
            // The synthetic connector received exactly the published asset URL; nothing else was opened.
            assertEquals(listOf(release.asset.url), requested.toList())
            assertTrue(failed.message, failed.message.contains("Synthetic test connector"))
        } else {
            assertTrue("Offline Update is refused before any request", requested.isEmpty())
        }
        // The prompt now follows the explicit action: it shows the failure and an in-app Retry, never Install.
        compose.waitUntil(10_000) { prompt().isNotEmpty() }
        compose.onNodeWithText(failed.message).assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        compose.onNodeWithText("Install").assertDoesNotExist()
        compose.onNodeWithText("Allow installs").assertDoesNotExist()
        // No partial or APK file remains in the isolated private directory.
        assertTrue(File(files, "app-update").listFiles().orEmpty().isEmpty())
        compose.onNodeWithText("Close").performClick()
        compose.waitUntil(10_000) { prompt().isEmpty() }
    }
}
