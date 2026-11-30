package com.plasticbuild.ripple

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.plasticbuild.ripple.ui.RippleCaptureScreen
import com.plasticbuild.ripple.ui.theme.RippleTheme

/** Shared/highlighted text is previewed before a destination is chosen. Never borrows a capture. */
class SelectedTextSearchActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        ThemeSupport.initialize(this)
        val selection = SelectedTextSearch.incoming(intent)
        setContent { RippleTheme {
            var engine by rememberSaveable { mutableStateOf<String?>(null) }
            Surface(Modifier.fillMaxSize()) {
                if (selection == null) Column(Modifier.safeDrawingPadding().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("Select or share text between 1 and ${SelectedTextSearch.MAX_TEXT} characters.")
                    TextButton(onClick = { finish() }) { Text("Close") }
                } else if (engine == null) Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Search selected text", style = MaterialTheme.typography.headlineSmall)
                    SelectionContainer { Text(selection, Modifier.testTag("shared-text-preview")) }
                    Text("Choose where to search. Search sends this text to the named destination. This action includes text only.")
                    val destinations=SearchSupport.destinations(this@SelectedTextSearchActivity)
                    if(destinations.isEmpty())Text("Enable Local AI, Lumo, Google AI, Duck.ai or Brave AI in Search Engines to search text.")
                    destinations.forEach { name ->
                        OutlinedButton(onClick = {
                            engine = name
                        }, modifier = Modifier.fillMaxWidth().testTag("shared-text-engine-$name")) { Text("Search with ${EngineSupport.label(name)}") }
                    }
                    TextButton(onClick = { finish() }) { Text("Cancel") }
                } else RippleCaptureScreen(screenshot = null, onClose = { finish() }, initialText = selection, initialTextEngine = engine)
            }
        } }
    }
}
