package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.view.ViewGroup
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
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.ui.RippleCaptureScreen
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Generated pixels and isolated preferences only. The assistant transport is replaced; the shared-host client no longer exists. */
@RunWith(AndroidJUnit4::class)
class ScreenSearchLocalOnlyInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "screen-consent-test-${UUID.randomUUID()}-"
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
    private val visible = mutableStateOf(true)
    private var root: View? = null
    private lateinit var image: Bitmap
    private val chatAttempts = AtomicInteger()
    private val routerField = ChatProviders::class.java.getDeclaredField("router").apply { isAccessible = true }
    private var oldRouter: Any? = null

    @Before fun prepare() {
        assertSharedImageHostingAbsent()
        oldRouter = routerField.get(null)
        val noNetwork = ChatCompletionBackend { _, _, _, _, _ ->
            chatAttempts.incrementAndGet()
            throw IOException("Synthetic test: no assistant request is sent")
        }
        routerField.set(null, ChatProviderRouter(noNetwork, noNetwork))
        isolated.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true)
            .putBoolean("prepare_other_search_engines", true)
            .putBoolean("engine_enabled_Local AI", false)
            .putBoolean("engine_enabled_Lumo", true)
            .putBoolean("engine_enabled_Google", true)
            .putBoolean("engine_enabled_Bing", true)
            .putBoolean("engine_enabled_TinEye", true).commit()
        isolated.getSharedPreferences("ui_prefs", 0).edit()
            .putString("search_engine_order", "Lumo,Google,Bing,TinEye,Local AI").commit()
        image = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888)
        Canvas(image).apply {
            drawColor(Color.WHITE)
            drawText("Synthetic screen only", 20f, 100f, Paint().apply { color = Color.BLACK; textSize = 24f })
        }
        compose.setContent {
            val resultOwner = requireNotNull(LocalActivityResultRegistryOwner.current)
            CompositionLocalProvider(LocalContext provides isolated, LocalActivityResultRegistryOwner provides resultOwner) {
                val view = LocalView.current
                SideEffect { root = view.rootView }
                MaterialTheme { if (visible.value) RippleCaptureScreen(image, onClose = {}, searchModeOverride = false) }
            }
        }
        compose.waitForIdle()
    }

    @After fun cleanup() {
        // Cancel composable jobs and discard staged synthetic conversations before restoring real transports.
        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        compose.runOnIdle { LumoSupport.endSession() }

        oldRouter?.let { routerField.set(null, it) }
        synchronized(names) { names.toList() }.forEach { base.getSharedPreferences(prefix + it, 0).edit().clear().commit() }
        directory.deleteRecursively()
        if (::image.isInitialized) image.recycle()
    }

    @Test fun allOnlineTabsStageWithoutUploadsOrHiddenWebViewsEvenWithPreloadEnabled() {
        fullScreen()
        compose.waitUntil(10_000) {
            var staged = false
            compose.runOnIdle { staged = LumoSupport.conversation(LumoSupport.imageUrl())?.stagedAttachments?.size == 1 }
            staged
        }
        compose.onNodeWithText("Screen selection").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send message").assertIsEnabled()
        compose.runOnIdle {
            val chat = requireNotNull(LumoSupport.conversation(LumoSupport.imageUrl()))
            assertTrue(chat.messages.isEmpty())
            assertFalse(chat.busy)
        }
        listOf("Google").forEach { engine ->
            choose(engine)
            compose.onNodeWithText("Send to $engine").assertIsDisplayed()
            assertNoWebViews()
        }
        // Longer than the optional web-preload settle delay; no upload may arrive late.
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertSharedImageHostingAbsent()
        assertEquals(0, chatAttempts.get())
    }



    private fun fullScreen() { compose.onNodeWithText("Fullscreen").performClick(); compose.waitForIdle() }
    private fun choose(name: String) { compose.onNode(hasText(name) and hasClickAction()).performClick(); compose.waitForIdle() }
    private fun assertNoWebViews() = compose.runOnIdle {
        fun count(view: View): Int = (if (view is WebView) 1 else 0) +
            (if (view is ViewGroup) (0 until view.childCount).sumOf { count(view.getChildAt(it)) } else 0)
        assertEquals("No browser is created before explicit Send", 0, count(requireNotNull(root)))
    }
}
