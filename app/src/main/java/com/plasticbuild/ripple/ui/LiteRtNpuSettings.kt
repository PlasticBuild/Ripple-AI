package com.plasticbuild.ripple.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.plasticbuild.ripple.LocalModelCatalog
import com.plasticbuild.ripple.LocalModelManager
import com.plasticbuild.ripple.LocalModelPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Retired .litertlm files remain removable; this UI cannot select, download or load them. */
@Composable
internal fun RetiredLiteRtStorageSettings() {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val installation by LocalModelManager.installationRevision.collectAsStateWithLifecycle()
    val profile=LocalModelCatalog.liteRtGemma4Sm8750
    var refresh by remember { mutableIntStateOf(0) }
    var bytes by remember { mutableLongStateOf(0L) }
    var removing by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    LaunchedEffect(context,installation,refresh) {
        bytes=withContext(Dispatchers.IO) { LocalModelManager.downloadedBytes(context,profile.id) }
    }
    if(bytes<=0L)return
    Column(Modifier.fillMaxWidth().testTag("retired-litert-storage"),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Text("Retired LiteRT model storage",style=MaterialTheme.typography.titleMedium)
        Text("The old Gemma 4 E2B LiteRT pack is no longer selectable. Its files stay on this phone until you remove them. Gemma GGUF models are separate and unaffected.",style=MaterialTheme.typography.bodySmall)
        Text(android.text.format.Formatter.formatFileSize(context,bytes),style=MaterialTheme.typography.bodySmall)
        TextButton(enabled=!removing,onClick={confirm=true},modifier=Modifier.testTag("remove-retired-litert")) {
            Text(if(removing) "Removing…" else "Remove retired pack")
        }
    }
    if(confirm) BlurredAlertDialog(onDismissRequest={confirm=false},title={Text("Remove retired pack?")},
        text={Text("Only the old LiteRT model files will be removed. Chats and Gemma GGUF models are kept.")},
        confirmButton={TextButton(onClick={confirm=false;removing=true;scope.launch {
            try { LocalModelManager.delete(context,profile.id).join() } finally { removing=false;refresh++ }
        }}) {Text("Remove")}},dismissButton={TextButton(onClick={confirm=false}) {Text("Cancel")}})
}

/** Historical pure formatting shared with GenieX; it grants no model admission or download action. */
internal object LiteRtNpuText {
    fun compatibility(supported: Boolean, soc: String?): String {
        val phone = soc?.let { "This phone reports chipset $it." } ?: "This phone does not report its chipset."
        return "Compatibility: the Gemma 4 E2B NPU file is compiled for the Snapdragon 8 Elite (SM8750) NPU only. $phone " +
            (if (supported) "It is supported." else "It cannot run this model; other Local AI models keep working on Rust CPU.") +
            " Photos, Thinking, Automatic and Fusion are not available with this model."
    }

    fun download(downloaded: Long, total: Long, phase: LocalModelPhase?, format: (Long) -> String): String {
        val done = downloaded.coerceIn(0L, total.coerceAtLeast(0L))
        val percent = if (total > 0L) (done * 100 / total).toInt() else 0
        return when {
            phase == LocalModelPhase.VERIFYING -> "Verifying ${format(total)} download…"
            phase == LocalModelPhase.DOWNLOADING -> "Downloading ${format(done)} of ${format(total)} ($percent%)"
            done > 0L -> "Paused at ${format(done)} of ${format(total)} ($percent%)"
            else -> "Download size ${format(total)}"
        }
    }
}
