package com.plasticbuild.ripple

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.ui.theme.RippleTheme

/** Text searches from full-screen translation have no resumed CTS results owner. */
class NativeSearchActivity : ComponentActivity() {
    private var chatUrl: String? = null
    private var screenDismissal: ScreenSessionDismissal? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        screenDismissal = ScreenSessionDismissal(this, Runnable { finish() })
        if (screenDismissal?.check() == false) return
        ThemeSupport.initialize(this)
        val url = intent.getStringExtra("chat_url") ?: run { finish(); return }
        val conversation = LumoSupport.conversation(url) ?: run { finish(); return }
        val title = conversation.provider.title
        chatUrl = url
        setContent { RippleTheme {
            Surface(color = MaterialTheme.colorScheme.background) {
                Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        IconButton(onClick = { finish() }) { Icon(Icons.Default.Close, "Close $title") }
                    }
                    NativeSearchChat(url, Modifier.weight(1f).fillMaxWidth())
                }
            }
        } }
    }
    override fun onResume() { super.onResume(); screenDismissal?.check() }
    override fun onPause() { screenDismissal?.check(); super.onPause() }
    override fun onDestroy() {
        screenDismissal?.close(); screenDismissal = null
        if (isFinishing) chatUrl?.let(LumoSupport::closeSearchConversation)
        super.onDestroy()
    }
    companion object {
        @JvmStatic fun open(context: Context, url: String) {
            val intent = Intent(context, NativeSearchActivity::class.java).putExtra("chat_url", url)
            if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }
}
