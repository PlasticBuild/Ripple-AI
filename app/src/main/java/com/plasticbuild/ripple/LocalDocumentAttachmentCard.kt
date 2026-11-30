package com.plasticbuild.ripple

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID

/** Only an explicit user action exports original/result bytes outside Ripple's private chat store. */
internal object LocalDocumentFiles {
    private val transientPrefix = "ghost-${UUID.randomUUID()}-"
    private val ownedName = Regex("(?:ghost-[a-f0-9-]{36}-)?[a-f0-9-]{36}\\.[a-z0-9]{1,10}")

    internal fun cleanupTransient(context: Context) {
        File(context.cacheDir, "document-edits").listFiles().orEmpty()
            .filter { it.isFile && ownedName.matches(it.name) && it.name.startsWith("ghost-") && !it.name.startsWith(transientPrefix) }
            .forEach { it.delete() }
    }

    internal fun prepareExport(context: Context, attachment: LumoAttachment, owner: LumoConversation? = null): File {
        val document = requireNotNull(attachment.document)
        if (owner?.canExportFiles() == false) throw IOException("This chat has closed. Open the file from its saved chat instead.")
        val folder = File(context.cacheDir, "document-edits").apply {
            if (!isDirectory && !mkdirs()) throw IOException("Could not prepare the document file.")
        }
        var retained = folder.listFiles().orEmpty().filter { it.isFile && ownedName.matches(it.name) }.sumOf(File::length)
        folder.listFiles().orEmpty().filter { it.isFile && ownedName.matches(it.name) }.sortedBy(File::lastModified).forEach { file ->
            if (retained + document.size > 48L * 1024 * 1024 || file.lastModified() < System.currentTimeMillis() - 86_400_000L) {
                val size = file.length(); if (file.delete()) retained -= size
            }
        }
        val extension = attachment.name.substringAfterLast('.', "bin").lowercase(Locale.ROOT)
            .takeIf { it.matches(Regex("[a-z0-9]{1,10}")) } ?: "bin"
        val file = File(folder, "${if (owner?.ghost == true) transientPrefix else ""}${UUID.randomUUID()}.$extension")
        try {
            file.writeBytes(document.bytes)
            if (owner?.ghost == true && !owner.trackGhostExport(file))
                throw IOException("This ghost chat has closed. Its temporary file was discarded.")
            if (owner?.canExportFiles() == false) throw IOException("This chat has closed. Its temporary file was discarded.")
            return file
        } catch (failure: Throwable) { file.delete(); throw failure }
    }

    fun intent(context: Context, attachment: LumoAttachment, share: Boolean, owner: LumoConversation? = null): Intent {
        val document = requireNotNull(attachment.document)
        val file = prepareExport(context, attachment, owner)
        val uri = try { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file) }
            catch (failure: Throwable) { file.delete(); throw failure }
        val target = if (share) Intent(Intent.ACTION_SEND).setType(document.mime).putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, attachment.name)
        else Intent(Intent.ACTION_VIEW).setDataAndType(uri, document.mime)
        return target.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri(attachment.name, uri) }
    }

    fun save(context: Context, document: LumoDocument, uri: Uri) {
        if (uri.scheme != "content") throw IOException("Choose a document destination with Save file.")
        context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(document.bytes); it.flush() }
            ?: throw IOException("The destination could not be opened. The file is still in chat.")
    }
}

/** Immutable receipt prevents a late destination picker from saving a newer attachment. */
internal data class LocalDocumentSave(val document: LumoDocument, val name: String)

@Composable
internal fun LocalDocumentAttachmentCard(attachment: LumoAttachment, text: Color, owner: LumoConversation? = null) {
    val document = attachment.document ?: return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember(attachment) { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var guard by remember { mutableStateOf<String?>(null) }
    var pendingSave by remember { mutableStateOf<LocalDocumentSave?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(document.mime)) { uri ->
        val receipt = pendingSave; pendingSave = null
        ExternalActivityGuard.finish(context, guard); guard = null
        if (uri != null && receipt != null && owner?.canExportFiles() != false) scope.launch {
            try { withContext(Dispatchers.IO) {
                if (owner?.canExportFiles() == false) throw IOException("This chat has closed. The file was not saved.")
                LocalDocumentFiles.save(context, receipt.document, uri)
            }; status = "File saved." }
            catch (failure: Exception) { status = failure.message ?: "Could not save the file. It remains in chat." }
            finally { working = false }
        } else working = false
    }
    DisposableEffect(attachment, owner) { onDispose { pendingSave = null; working = false } }
    fun open(share: Boolean) { scope.launch {
        working = true
        var lease: String? = null
        try {
            val intent = withContext(Dispatchers.IO) { LocalDocumentFiles.intent(context, attachment, share, owner) }
            if (owner?.canExportFiles() == false) throw IOException("This chat has closed.")
            lease = ExternalActivityGuard.begin(context)
            context.startActivity(if (share) Intent.createChooser(intent, "Share file") else intent)
            status = null
        } catch (_: Exception) {
            ExternalActivityGuard.finish(context, lease)
            status = if (share) "No available app could share this file. Use Save file." else "No viewer is available for this format. Use Save file or Share file."
        } finally { working = false }
    } }
    val fileType = remember(attachment.name) {
        attachment.name.substringAfterLast('.', "").takeIf { it.matches(Regex("[A-Za-z0-9]{1,10}")) }
            ?.uppercase(Locale.ROOT) ?: "File"
    }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).testTag("local-document-attachment")) {
        Text(attachment.name, color = text, style = MaterialTheme.typography.titleSmall)
        Text("$fileType · ${android.text.format.Formatter.formatShortFileSize(context, document.size.toLong())}", color = text.copy(alpha = .7f), style = MaterialTheme.typography.labelSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { open(false) }, enabled = !working, modifier = Modifier.testTag("local-document-open")) { Text("Open file") }
            TextButton(onClick = {
                if (owner?.canExportFiles() != false) try {
                    pendingSave = LocalDocumentSave(document, attachment.name)
                    working = true; guard = ExternalActivityGuard.begin(context); save.launch(attachment.name)
                } catch (_: Exception) {
                    ExternalActivityGuard.finish(context, guard); guard = null; pendingSave = null; working = false
                    status = "No document destination is available."
                }
            }, enabled = !working, modifier = Modifier.testTag("local-document-save")) { Text("Save file") }
            TextButton(onClick = { open(true) }, enabled = !working, modifier = Modifier.testTag("local-document-share")) { Text("Share file") }
        }
        status?.let { Text(it, color = text, style = MaterialTheme.typography.bodySmall) }
    }
}
