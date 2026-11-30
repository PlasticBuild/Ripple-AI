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
import java.util.UUID

/** Explicit file actions operate on the returned PDF bytes, never a website or screenshot. */
internal object LocalPdfFiles {
    private val transientPrefix = "ghost-${UUID.randomUUID()}-"
    internal fun cleanupTransient(context: Context) {
        LocalDocumentFiles.cleanupTransient(context)
        File(context.cacheDir, "pdf-edits").listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith("ghost-") && !it.name.startsWith(transientPrefix) }
            .forEach { it.delete() }
    }

    internal fun prepareExport(context: Context, attachment: LumoAttachment, owner: LumoConversation? = null): File {
        val pdf=requireNotNull(attachment.pdf)
        val folder=File(context.cacheDir,"pdf-edits").apply { if(!isDirectory && !mkdirs())throw IOException("Could not prepare the PDF file.") }
        folder.listFiles().orEmpty().sortedBy(File::lastModified).let { files ->
            var retained=files.sumOf(File::length)
            for(file in files) if(retained+pdf.size>48L*1024*1024 || file.lastModified()<System.currentTimeMillis()-86_400_000L) {
                val bytes=file.length();if(file.delete())retained-=bytes
            }
        }
        val file=File(folder,"${if(owner?.ghost == true) transientPrefix else ""}${UUID.randomUUID()}.pdf")
        try { file.writeBytes(pdf.bytes) } catch(failure:Throwable) { file.delete();throw failure }
        if (owner?.ghost == true && !owner.trackGhostExport(file))
            throw IOException("This ghost chat has closed. Its temporary PDF was discarded.")
        return file
    }

    fun intent(context: Context, attachment: LumoAttachment, share: Boolean, owner: LumoConversation? = null): Intent {
        val file = prepareExport(context, attachment, owner)
        val uri = try { FileProvider.getUriForFile(context,"${context.packageName}.fileprovider",file) }
            catch (failure: Throwable) { if (owner?.ghost == true) file.delete(); throw failure }
        val target=if(share) Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM,uri)
            .putExtra(Intent.EXTRA_SUBJECT,attachment.name)
        else Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/pdf")
        return target.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData=ClipData.newRawUri(attachment.name,uri) }
    }

    fun save(context: Context, pdf: LumoPdf, uri: Uri) {
        if(uri.scheme!="content")throw IOException("Choose a document destination with Save PDF.")
        context.contentResolver.openOutputStream(uri,"wt")?.use { it.write(pdf.bytes);it.flush() }
            ?: throw IOException("The PDF destination could not be opened. The edited file is still in chat.")
    }
}

@Composable
internal fun LocalPdfAttachmentCard(attachment: LumoAttachment, text: Color, owner: LumoConversation? = null) {
    val pdf=attachment.pdf ?: return
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var status by remember(attachment) { mutableStateOf<String?>(null) }
    var working by remember(attachment) { mutableStateOf(false) }
    var previewOpen by remember(attachment, owner) { mutableStateOf(false) }
    var guard by remember { mutableStateOf<String?>(null) }
    val save=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        ExternalActivityGuard.finish(context,guard);guard=null
        if(uri!=null)scope.launch {
            working=true
            try { withContext(Dispatchers.IO) { LocalPdfFiles.save(context,pdf,uri) };status="PDF saved." }
            catch(failure:Exception) { status=failure.message ?: "Could not save the PDF. The file remains in chat." }
            finally { working=false }
        }
    }
    fun share() { scope.launch {
        working=true
        var lease:String?=null
        try {
            val intent=withContext(Dispatchers.IO) { LocalPdfFiles.intent(context,attachment,true,owner) }
            lease=ExternalActivityGuard.begin(context)
            context.startActivity(Intent.createChooser(intent,"Share PDF"))
            status=null
        } catch(failure:Exception) {
            ExternalActivityGuard.finish(context,lease)
            status="No available app could share this PDF. Use Save PDF."
        } finally { working=false }
    } }
    Column(Modifier.fillMaxWidth().padding(top=8.dp).testTag("local-pdf-attachment")) {
        Text(attachment.name,color=text,style=MaterialTheme.typography.titleSmall)
        Text("PDF · ${pdf.size} bytes",color=text.copy(alpha=.7f),style=MaterialTheme.typography.labelSmall)
        Row(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
            TextButton(onClick={ previewOpen=true;status=null },enabled=!working&&!previewOpen&&owner?.canExportFiles()!=false,
                modifier=Modifier.testTag("local-pdf-open")) { Text("Open PDF") }
            TextButton(onClick={
                try { guard=ExternalActivityGuard.begin(context);save.launch(attachment.name) }
                catch(failure:Exception) { ExternalActivityGuard.finish(context,guard);guard=null;status="No document destination is available." }
            },enabled=!working,modifier=Modifier.testTag("local-pdf-save")) { Text("Save PDF") }
            TextButton(onClick={share()},enabled=!working,modifier=Modifier.testTag("local-pdf-share")) { Text("Share PDF") }
        }
        if(previewOpen) InlinePdfPreview(pdf,attachment.name,text,owner,onClose={previewOpen=false})
        status?.let { Text(it,color=text,style=MaterialTheme.typography.bodySmall) }
    }
}
