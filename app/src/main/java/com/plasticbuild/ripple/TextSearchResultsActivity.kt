package com.plasticbuild.ripple

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.plasticbuild.ripple.ui.RippleCaptureScreen
import com.plasticbuild.ripple.ui.theme.RippleTheme

/** Internal results owner after an explicit text-search choice, including full-screen translation. */
class TextSearchResultsActivity : ComponentActivity() {
    private var screenDismissal: ScreenSessionDismissal? = null
    override fun onResume() { super.onResume(); screenDismissal?.check() }
    override fun onPause() { screenDismissal?.check(); super.onPause() }
    override fun onDestroy() {
        screenDismissal?.close()
        screenDismissal = null
        super.onDestroy()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        screenDismissal = ScreenSessionDismissal(this, Runnable { finish() })
        if (screenDismissal?.check() == false) return
        enableEdgeToEdge()
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        ThemeSupport.initialize(this)
        val text = intent.getStringExtra(TEXT)
        val engine = intent.getStringExtra(ENGINE)
        if (!SelectedTextSearch.valid(text) || engine !in SearchSupport.destinations(this)) { finish(); return }
        val ghost = intent.getBooleanExtra(GHOST, false)
        if (ghost && !ghostEngine(engine)) { finish(); return }
        val context = if (ghost) null else intent.getStringExtra(CONTEXT)
        setContent { RippleTheme {
            RippleCaptureScreen(screenshot = null, onClose = { finish() }, initialText = text,
                initialTextEngine = engine, initialTextContext = context, privateTextHandoff = ghost)
        } }
    }
    companion object {
        private const val TEXT = "selected_text"
        private const val ENGINE = "text_search_engine"
        private const val CONTEXT = "cached_text_context"
        internal const val GHOST = "ghost_selection"
        @JvmStatic fun ghostEngine(engine: String?) = engine == "Local AI" || engine == "Lumo"
        @JvmStatic fun open(context: Context, text: String, engine: String, quietContext: String?) =
            launch(context, text, engine, quietContext, false)
        @JvmStatic fun openGhost(context: Context, text: String, engine: String) =
            launch(context, text, engine, null, true)
        private fun launch(context: Context, text: String, engine: String, quietContext: String?, ghost: Boolean) {
            if (!SelectedTextSearch.valid(text) || engine !in SearchSupport.destinations(context) ||
                (ghost && !ghostEngine(engine)) || !ScreenSessionDismissal.captureAllowed(context)) return
            val intent = Intent(context, TextSearchResultsActivity::class.java)
                .putExtra(TEXT, text).putExtra(ENGINE, engine)
            if (ghost) intent.putExtra(GHOST, true)
            else intent.putExtra(CONTEXT, quietContext?.take(SelectedTextSearch.MAX_CONTEXT))
            if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }
}
