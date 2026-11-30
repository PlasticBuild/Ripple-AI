package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.ui.RippleCaptureScreen
import org.junit.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Opt-in, root-controlled NETWORK-DISABLED emulator only. No device setting is changed here.
 * Exact CaptureScreen path, synthetic image, real private JPEG preparation; the shared-host client no longer exists.
 * Observes landing navigation/WebView creation; does not claim a completed remote fetch.
 */
@RunWith(AndroidJUnit4::class)
class DirectPreparationLifecycleInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "direct108-${UUID.randomUUID()}"
    private val names = mutableSetOf<String>()
    private val fixture = File(base.cacheDir, "search-upload/$prefix")
    // This path is outside the fixture and need not exist. Its mapping detects poisoned roots.
    private val baseProbe = File(base.cacheDir, "search-upload/$prefix-base-probe.jpg")
    private var baseProbeUri: Uri? = null
    private val armed = AtomicBoolean()
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val preparations = AtomicInteger()
    private val preparationThreads = Collections.newSetFromMap(ConcurrentHashMap<Thread, Boolean>())
    @Volatile private var gateCaller = "not entered"
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = File(fixture, "no-backup")
        override fun getCacheDir(): File {
            val frames = Thread.currentThread().stackTrace
            val cacheFrame = frames.indexOfFirst { it.methodName == "getCacheDir" && it.className.startsWith(DirectPreparationLifecycleInstrumentedTest::class.java.name) }
            // FileProvider can also request cacheDir later; count/gate only the direct caller.
            val direct = cacheFrame >= 0 && frames.getOrNull(cacheFrame + 1)?.className?.startsWith("com.plasticbuild.ripple.DirectImageUpload") == true
            if (direct) {
                preparationThreads += Thread.currentThread()
                preparations.incrementAndGet()
                if (armed.compareAndSet(true, false)) {
                    check(Looper.myLooper() != Looper.getMainLooper()) { "Preparation gate must never block Main" }
                    gateCaller = Thread.currentThread().name
                    entered.countDown()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    while (release.count > 0 && System.nanoTime() < deadline) {
                        try { release.await(20, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { }
                    }
                    check(release.count == 0L) { "Synthetic direct-preparation gate timed out" }
                }
            }
            return fixture
        }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            synchronized(names) { names += name }
            return base.getSharedPreferences("$prefix-$name", mode)
        }
    }
    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
    private lateinit var owner: Owner
    private lateinit var image: Bitmap
    private var rootView: View? = null
    private var configured = false
    private val visible = mutableStateOf(true)

    @Before fun setup() {
        assumeTrue("Opt in only on an offline synthetic-fixture emulator",
            InstrumentationRegistry.getArguments().getString("directPreparationOffline") == "true")
        assumeTrue("Disable emulator networking before running; fixture does not change device settings",
            base.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
        // FileProvider caches authority roots process-wide. Seed them with the REAL Context,
        // never our cacheDir wrapper, so deleting this fixture cannot break subsequent callers.
        baseProbeUri = FileProvider.getUriForFile(base, base.packageName + ".fileprovider", baseProbe)
        assertEquals("content", baseProbeUri!!.scheme)
        configured = true
        isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
            .putBoolean("prepare_other_search_engines", false)
            .putBoolean("engine_enabled_Google", true)
            .putBoolean("engine_enabled_Bing", false)
            .putBoolean("engine_enabled_TinEye", false)
            .putBoolean("engine_enabled_Lumo", false)
            .putBoolean("engine_enabled_Local AI", false).commit()
        isolated.getSharedPreferences("ui_prefs", 0).edit().putString("search_engine_order", "Google,Bing,TinEye,Lumo,Local AI").commit()
        image = Bitmap.createBitmap(160, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.WHITE) }
        compose.runOnUiThread { owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED } }
        compose.setContent {
            val resultOwner = requireNotNull(LocalActivityResultRegistryOwner.current)
            CompositionLocalProvider(LocalContext provides isolated, LocalLifecycleOwner provides owner,
                LocalActivityResultRegistryOwner provides resultOwner) {
                val view = LocalView.current
                SideEffect { rootView = view.rootView }
                MaterialTheme { if (visible.value) RippleCaptureScreen(image, onClose = {}, searchModeOverride = false) }
            }
        }
        compose.waitForIdle()
    }

    @After fun cleanup() {
        if (!configured) return
        var workersStopped = false
        try {
            try { compose.runOnIdle { visible.value = false }; compose.waitForIdle() }
            finally {
                try {
                    if (::owner.isInitialized) InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        owner.registry.currentState = Lifecycle.State.DESTROYED
                    }
                } finally { release.countDown() }
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (preparing() && System.nanoTime() < deadline) Thread.sleep(10)
            check(!preparing()) { "Synthetic JPEG worker did not unwind; retain fixture/bitmap rather than recycle in use" }
            compose.waitForIdle() // Drain the prepare wrapper's cancellation/file-cleanup continuation.
            workersStopped = true
        } finally {
            try { assertSharedImageHostingAbsent() }
            finally {
                try {
                    synchronized(names) { names.toList() }.forEach { base.getSharedPreferences("$prefix-$it", 0).edit().clear().commit() }
                    // Only this UUID fixture's directory; never clear the app's upload cache.
                    check(fixture.canonicalFile.parentFile == File(base.cacheDir, "search-upload").canonicalFile)
                    if (workersStopped) {
                        fixture.deleteRecursively()
                        if (::image.isInitialized) image.recycle()
                    }
                } finally {
                    // Verify the real app's mapping after fixture cleanup, even if another cleanup check failed.
                    baseProbeUri?.let { original ->
                        assertEquals("FileProvider must retain real application cache roots", original,
                            FileProvider.getUriForFile(base, base.packageName + ".fileprovider", baseProbe))
                    }
                }
            }
        }
    }

    private fun waitFor(stage: String, condition: () -> Boolean) {
        try { compose.waitUntil(5_000, condition) }
        catch (failure: Throwable) {
            val tree = runCatching { compose.onRoot(useUnmergedTree = true).printToString().take(10_000) }.getOrDefault("No semantics")
            throw AssertionError("$stage: lifecycle=${owner.registry.currentState}, " +
                "preparations=${preparations.get()}, entered=${entered.count == 0L}, gateCaller=$gateCaller, " +
                "clock=${compose.mainClock.currentTime}\n$tree", failure)
        }
    }
    private fun browsers(): List<WebView> {
        val found = mutableListOf<WebView>()
        compose.runOnIdle {
            fun walk(view: View) {
                if (view is WebView) found += view
                if (view is ViewGroup) repeat(view.childCount) { walk(view.getChildAt(it)) }
            }
            rootView?.let(::walk)
        }
        return found
    }
    private fun preparing() = preparationThreads.any { thread ->
        thread.stackTrace.any { it.className.startsWith("com.plasticbuild.ripple.DirectImageUpload") }
    }
    private fun preparedFiles() = File(fixture, "search-upload").listFiles().orEmpty()
        .filter { it.isFile && it.name.startsWith("crop-") && it.extension == "jpg" }
    private fun beginDirect() {
        compose.onNodeWithText("Fullscreen").performClick()
        assertEquals("Selecting an area must not prepare an online upload", 0, preparations.get())
        assertSharedImageHostingAbsent()
        // Google now prepares its local JPEG directly from the explicit Send action.
        // Arm before that action so the pending worker, rather than a later retry, is owned here.
        armed.set(true)
        compose.onNodeWithText("Send to Google").performClick()
        waitFor("real direct preparation entered gate") { entered.count == 0L }
        assertEquals(1, preparations.get())
        assertSharedImageHostingAbsent()
        assertTrue("A pending JPEG must not publish its provider page", browsers().isEmpty())
    }

    @Test fun pauseDiscardsPendingLandingAndReturnRequiresExplicitDirectRetry() {
        beginDirect()

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        release.countDown()
        waitFor("pending UI released after pause") {
            compose.onAllNodesWithText("Upload directly to Google").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Image preparation paused. Tap Retry to continue.").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        waitFor("paused JPEG worker unwinds") { !preparing() }
        compose.waitForIdle()
        assertTrue("Canceled preparation must delete its private JPEG", preparedFiles().isEmpty())
        assertTrue("No provider page may be created while paused", browsers().isEmpty())
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        assertTrue(browsers().isEmpty())
        assertEquals(1, preparations.get())
        assertSharedImageHostingAbsent()
        compose.onNodeWithText("Retry").performClick()
        waitFor("explicit retry publishes a fresh provider page") { browsers().size == 1 }
        assertEquals(2, preparations.get())
        assertSharedImageHostingAbsent()
    }

    @Test fun replacementSelectionOwnsItsPageAfterCanceledWorkerFinishes() {
        beginDirect()
        compose.onNodeWithContentDescription("Collapse results").performClick()
        compose.onNodeWithText("Fullscreen").performClick()
        compose.onNodeWithText("Send to Google").assertIsDisplayed()
        assertEquals("Replacing the selection still requires explicit Send", 1, preparations.get())
        compose.onNodeWithText("Send to Google").performClick()
        waitFor("replacement selection publishes its own page") { browsers().size == 1 }
        val replacementBrowser = browsers().single()
        assertEquals(2, preparations.get())
        release.countDown()
        waitFor("stale canceled JPEG worker unwinds") { !preparing() }
        compose.waitForIdle()
        assertSame("The old worker must not replace or dispose the newer page", replacementBrowser, browsers().single())
        assertEquals("Only the replacement selection's private JPEG remains", 1, preparedFiles().size)
        assertSharedImageHostingAbsent()
    }

    @Test fun disposalDiscardsPendingLandingAndPrivateJpeg() {
        beginDirect()
        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        release.countDown()
        waitFor("disposed JPEG worker unwinds") { !preparing() }
        compose.waitForIdle()
        assertTrue("Disposed preparation must not publish a provider page", browsers().isEmpty())
        assertTrue("Disposed preparation must delete its private JPEG", preparedFiles().isEmpty())
        assertEquals(1, preparations.get())
        assertSharedImageHostingAbsent()
        assertFalse("Preparation does not own the source bitmap", image.isRecycled)
    }

    @Test fun committedTokenAndPendingNativeChoiceSurvivePauseAndForegroundCollapse() {
        beginDirect()
        release.countDown()
        waitFor("provider page created") { browsers().size == 1 }
        val browser = browsers().single()
        compose.onNodeWithContentDescription("Collapse results").performClick()
        compose.onNodeWithContentDescription("Expand results").performClick()
        assertSame(browser, browsers().single())
        // Synthetic same-origin HTML; no remote form, image upload, or external file picker.
        val fixtureUrl = "https://www.google.com/imghp"
        val fixtureTitle = "Direct preparation $prefix"
        fun pageState(): String {
            val history = browser.copyBackForwardList()
            return "url=${browser.url?.take(180)}, original=${browser.originalUrl?.take(180)}, " +
                "title=${browser.title?.take(100)}, progress=${browser.progress}, " +
                "history=${history.currentItem?.url?.take(180)}, index=${history.currentIndex}"
        }
        var beforeLoad = "not requested"
        var lastPage = "not observed"
        compose.runOnIdle {
            beforeLoad = pageState()
            browser.stopLoading() // Retire the offline landing request before replacing its document.
            // Null historyUrl defaults to about:blank, independently of the HTTPS base URL.
            browser.loadDataWithBaseURL(fixtureUrl,
                "<html><head><title>$fixtureTitle</title></head><body>Fixture</body></html>",
                "text/html", "UTF-8", fixtureUrl)
        }
        try {
            waitFor("synthetic page URL and title") {
                var ready = false
                compose.runOnIdle {
                    lastPage = pageState()
                    ready = browser.url == fixtureUrl && browser.title == fixtureTitle
                }
                ready
            }
        } catch (failure: Throwable) {
            throw AssertionError("Synthetic document did not replace landing page. Before: $beforeLoad; last: $lastPage", failure)
        }
        compose.onNodeWithText("Use Google’s upload control to continue with the selected area.").assertIsDisplayed()
        // The earlier collapse retires automatic steps; this existing manual chooser remains explicit.
        var received: Array<Uri>? = null
        var callbacks = 0
        compose.runOnIdle {
            val params = object : WebChromeClient.FileChooserParams() {
                override fun getMode() = WebChromeClient.FileChooserParams.MODE_OPEN
                override fun getAcceptTypes() = arrayOf("image/jpeg")
                override fun isCaptureEnabled() = false
                override fun getTitle(): CharSequence? = null
                override fun getFilenameHint(): String? = null
                override fun createIntent() = Intent(Intent.ACTION_GET_CONTENT).setType("image/jpeg")
            }
            assertTrue(browser.webChromeClient!!.onShowFileChooser(browser, ValueCallback { values -> callbacks++; received = values }, params))
        }
        compose.onNodeWithText("Use selected area").assertIsDisplayed()
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        assertEquals(0, callbacks)
        compose.onNodeWithText("Use selected area").performClick()
        assertEquals(1, callbacks)
        assertEquals(1, received?.size)
        assertEquals("content", received!!.single().scheme)
        assertEquals(1, preparations.get())
        assertSharedImageHostingAbsent()
        assertSame(browser, browsers().single())
        compose.onNodeWithText("Use Google’s upload control to continue with the selected area.").assertDoesNotExist()
    }
}
