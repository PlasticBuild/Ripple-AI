package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.BuildConfig
import com.plasticbuild.ripple.ui.RippleCaptureScreen
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Actual capture UI with synthetic pixels; local-only mode prevents online image preparation. */
@RunWith(AndroidJUnit4::class)
class OverlayBuildLabelInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val prefix = "overlay-label-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private lateinit var isolated: Context
    private lateinit var image: Bitmap
    private val visible = mutableStateOf(true)
    private val copies = AtomicInteger()
    private val label = BuildConfig.VERSION_NAME

    @Before fun prepare() {
        val host = compose.activity
        isolated = object : ContextWrapper(host) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(names) { names += name }
                return host.getSharedPreferences(prefix + name,mode)
            }
        }
        isolated.getSharedPreferences("circle_custom",0).edit()
            .putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY,true)
            .putBoolean(InterfaceAnimations.KEY,false)
            .putBoolean("prepare_other_search_engines",false)
            .putBoolean("lumo_background_enabled",false)
            .putBoolean("engine_enabled_Google",true)
            .putBoolean("engine_enabled_Bing",false)
            .putBoolean("engine_enabled_TinEye",false)
            .putBoolean("engine_enabled_Lumo",false)
            .putBoolean("engine_enabled_Local AI",false).commit()
        isolated.getSharedPreferences("ui_prefs",0).edit().putString("search_engine_order","Google,Bing,TinEye,Lumo,Local AI").commit()
        image = Bitmap.createBitmap(600,1000,Bitmap.Config.ARGB_8888)
        Canvas(image).apply {
            drawColor(Color.rgb(210,221,230))
            val paint = Paint().apply { color = Color.rgb(180,197,211) }
            for(y in 0 until 1000 step 80) drawRect(0f,y.toFloat(),600f,(y+40).toFloat(),paint)
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                MaterialTheme { if(visible.value) RippleCaptureScreen(image,onClose = {},searchModeOverride = false,
                    onCopyText = { copies.incrementAndGet() }) }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText(label).assertDoesNotExist()
    }

    @After fun cleanup() {
        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        if(::image.isInitialized && !image.isRecycled) image.recycle()
        synchronized(names) { names.forEach { compose.activity.deleteSharedPreferences(prefix + it) } }
    }

    @Test fun captureHeaderOmitsBuildBadgeAndKeepsItsCloseAndMenuControls() {
        compose.onNodeWithTag("capture-build-label").assertDoesNotExist()
        compose.onNodeWithText("Ripple").assertDoesNotExist()
        val closeBounds = compose.onNodeWithContentDescription("Close",useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val menuBounds = compose.onNodeWithContentDescription("Menu",useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(closeBounds.width > 0f); assertTrue(menuBounds.left > closeBounds.right)
        saveFrame("initial")
    }

    @Test fun accessibleCopyActionKeepsBuildBadgeAbsentWhenCopyModeEnds() {
        compose.onNodeWithContentDescription("Copy Text",useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(1,copies.get())
        compose.onNodeWithText(label).assertDoesNotExist()
        compose.onNodeWithText("Ripple").assertDoesNotExist()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithText(label).assertDoesNotExist()
        saveFrame("after-copy")
    }

    @Test fun selectingFullScreenDoesNotIntroduceBuildBadgeDuringSearchPreparation() {
        compose.onNodeWithContentDescription("Fullscreen",useUnmergedTree = true).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(label).assertDoesNotExist()
        compose.onNodeWithText("Ripple").assertDoesNotExist()
        saveFrame("after-selection")
    }

    private fun saveFrame(name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        try { File(isolated.getExternalFilesDir(null),"ripple128-build-label-$name.png").outputStream().use {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))
        } } finally { bitmap.recycle() }
    }
}
