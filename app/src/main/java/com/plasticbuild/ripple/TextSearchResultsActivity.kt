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
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        ThemeSupport.initialize(this)
        val text = intent.getStringExtra(TEXT)
        val engine = intent.getStringExtra(ENGINE)
        if (!SelectedTextSearch.valid(text) || engine !in SearchSupport.destinations(this)) { finish(); return }
        val context = intent.getStringExtra(CONTEXT)
        setContent { RippleTheme {
            RippleCaptureScreen(screenshot = null, onClose = { finish() }, initialText = text,
                initialTextEngine = engine, initialTextContext = context)
        } }
    }
    companion object {
        private const val TEXT = "selected_text"
        private const val ENGINE = "text_search_engine"
        private const val CONTEXT = "cached_text_context"
        @JvmStatic fun open(context: Context, text: String, engine: String, quietContext: String?) {
            if (!SelectedTextSearch.valid(text) || engine !in SearchSupport.destinations(context)) return
            val intent = Intent(context, TextSearchResultsActivity::class.java)
                .putExtra(TEXT, text).putExtra(ENGINE, engine).putExtra(CONTEXT, quietContext?.take(SelectedTextSearch.MAX_CONTEXT))
            if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }
}
