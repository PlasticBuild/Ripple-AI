package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.ui.RippleCaptureScreen
import com.plasticbuild.ripple.ui.components.CopyTextOverlayManager
import com.plasticbuild.ripple.ui.components.TextNode
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Real SmartScan UI/manager/shared Deferred with a gated synthetic recognition reader.
 * Local LifecycleRegistry events and direct shared-scan pause are component integration,
 * not actual Home/Activity callbacks, native OCR execution, accuracy or timing evidence.
 */
@RunWith(AndroidJUnit4::class)
class SmartScanLifecycleInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "smartscan-lifecycle-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val directory = File(base.cacheDir, prefix)
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = directory
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            synchronized(names) { names += name }
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    private class Owner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }
    private val owner = Owner()
    private val visible = mutableStateOf(true)
    private val worker = SupervisorJob()
    private val scope = CoroutineScope(worker + Dispatchers.Default)
    private val calls = AtomicInteger()
    private val entered = CompletableDeferred<Unit>()
    private val firstFinished = CompletableDeferred<Unit>()
    private val firstResult = CompletableDeferred<List<TextNode>>()
    private val payload = "https://example.com/synthetic-smartscan"
    private val words = listOf(TextNode("synthetic", payload, Rect(1, 1, 120, 20), emptyList()))
    private val shared = CaptureTextScan(scope) {
        when (calls.incrementAndGet()) {
            1 -> {
                entered.complete(Unit)
                try { firstResult.await() } finally { firstFinished.complete(Unit) }
            }
            2 -> words
            else -> error("Unexpected recognition restart")
        }
    }
    private val recognition = CopyTextOverlayManager::class.java.getDeclaredField("recognition").apply { isAccessible = true }
    private var original: CaptureTextScan<*>? = null
    private lateinit var manager: CopyTextOverlayManager
    private lateinit var image: Bitmap
    private val paused = "SmartScan paused. Tap Retry to continue."
    private val empty = "No links, phone numbers, email addresses or QR codes found."
    private val progress = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)

    @Before fun prepare() {
        isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
            .putBoolean(InterfaceAnimations.KEY, false)
            .putBoolean("prepare_other_search_engines", false)
            .putBoolean("lumo_background_enabled", false)
            .putBoolean("engine_enabled_Google", true)
            .putBoolean("engine_enabled_Bing", false)
            .putBoolean("engine_enabled_TinEye", false)
            .putBoolean("engine_enabled_Lumo", false)
            .putBoolean("engine_enabled_Local AI", false).commit()
        isolated.getSharedPreferences("ui_prefs", 0).edit()
            .putString("search_engine_order", "Google,Bing,TinEye,Lumo,Local AI").commit()
        image = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        compose.runOnUiThread {
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            manager = CopyTextOverlayManager(isolated, image, localOnly = true)
            original = recognition.get(manager) as CaptureTextScan<*>
            recognition.set(manager, shared)
            assertSame(shared, recognition.get(manager))
            // Deliberately never call prepareText(): no OCR/translation warm-up starts.
        }
        compose.setContent {
            val resultOwner = requireNotNull(LocalActivityResultRegistryOwner.current)
            CompositionLocalProvider(LocalContext provides isolated, LocalLifecycleOwner provides owner,
                LocalActivityResultRegistryOwner provides resultOwner) {
                MaterialTheme {
                    if (visible.value) RippleCaptureScreen(image, onClose = {}, searchModeOverride = false,
                        copyTextManager = manager)
                }
            }
        }
        compose.waitForIdle()
        assertEquals(0, calls.get())
    }

    @After fun cleanup() {
        try {
            try {
                compose.runOnIdle { visible.value = false }
                compose.waitForIdle()
            } finally {
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    owner.lifecycle.currentState = Lifecycle.State.DESTROYED
                    if (::manager.isInitialized) manager.release()
                }
            }
        } finally {
            // Independent escape even if UI cleanup/assertions fail; no blocking reader.
            firstResult.complete(emptyList())
            shared.close()
            worker.cancel()
            try { runBlocking { withTimeout(5_000) { worker.join() } } }
            finally {
                try {
                    original?.close()
                    if (::manager.isInitialized) original?.let { recognition.set(manager, it) }
                } finally {
                    synchronized(names) { names.toList() }.forEach {
                        base.getSharedPreferences(prefix + it, 0).edit().clear().commit()
                    }
                    directory.deleteRecursively()
                    // Keep the small borrowed capture valid until disposed QR work releases it.
                    // Do not recycle from this thread while a canceled pixel read could unwind.
                }
            }
        }
    }

    private fun startWaiting(): Deferred<List<TextNode>> {
        compose.onNode(hasText("SmartScan") and hasClickAction()).performClick()
        compose.waitUntil(5_000) { entered.isCompleted }
        compose.onNode(progress).assertIsDisplayed()
        compose.onNodeWithContentDescription("Close SmartScan").assertIsDisplayed()
        val producer = shared.start() // Returns the exact producer already started through the manager.
        assertTrue(producer.isActive)
        assertEquals(1, calls.get())
        return producer
    }

    private fun expectPaused() {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(paused).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(paused).assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        compose.onNodeWithText(empty).assertDoesNotExist()
        compose.onNodeWithText(payload).assertDoesNotExist()
        compose.onNode(progress).assertDoesNotExist()
    }

    private fun retryAndExpectResult() {
        compose.onNodeWithText("Retry").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(payload).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(payload).assertIsDisplayed()
        compose.onNodeWithText(paused).assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithText(empty).assertDoesNotExist()
    }

    @Test fun panelPauseKeepsSharedProducerAndLateCacheRequiresExplicitRetry() {
        val producer = startWaiting()
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        expectPaused()
        assertTrue("Panel owns only its waiter, not shared OCR", producer.isActive)
        firstResult.complete(words)
        compose.waitUntil(5_000) { producer.isCompleted }
        assertFalse(producer.isCancelled)
        assertSame(producer, shared.start())
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        expectPaused() // Late shared completion and resume must not publish or resubmit SmartScan.
        assertEquals(1, calls.get())
        retryAndExpectResult()
        assertSame(producer, shared.start())
        assertEquals(1, calls.get())
    }

    @Test fun sharedProducerPauseWhilePanelResumedIsNotAnEmptySuccessfulScan() {
        val producer = startWaiting()
        compose.runOnIdle {
            assertEquals(Lifecycle.State.RESUMED, owner.lifecycle.currentState)
            shared.pause() // Existing capture-owner operation; UI observer does not fire here.
        }
        compose.waitUntil(5_000) { producer.isCompleted && firstFinished.isCompleted }
        assertTrue(producer.isCancelled)
        expectPaused() // Exercises the recognizedText CancellationException branch directly.
        compose.runOnIdle { shared.resume() }
        compose.waitForIdle()
        expectPaused()
        assertEquals(1, calls.get())
        retryAndExpectResult()
        assertEquals(2, calls.get())
    }
}
