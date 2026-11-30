package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** Seekable private bytes: no provider URI, named document, export copy, browser, or network. */
internal object InlinePdfPreviewFiles {
    fun render(context: Context, pdf: LumoPdf, index: Int, targetWidth: Int): InlinePdfPreviewPage<Bitmap> {
        if (pdf.size !in 8..LumoAttachments.MAX_FILE_BYTES) throw IOException("PDF preview exceeds chat limits.")
        val data = pdf.bytes
        val descriptor = try { input(context, data) } finally { data.fill(0) }
        // PdfRenderer owns the supplied descriptor after a successful construction.
        val renderer = try { PdfRenderer(descriptor) } catch (failure: Throwable) {
            descriptor.close(); throw failure
        }
        renderer.use {
            if (renderer.pageCount <= 0 || index !in 0 until renderer.pageCount)
                throw IOException("This PDF page is unavailable.")
            renderer.openPage(index).use { page ->
                val (width, height) = InlinePdfPreviewSize.fit(page.width, page.height, targetWidth)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(AndroidColor.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return InlinePdfPreviewPage(index, renderer.pageCount, bitmap)
                } catch (failure: Throwable) { bitmap.recycle(); throw failure }
            }
        }
    }

    private fun input(context: Context, bytes: ByteArray): ParcelFileDescriptor {
        val raw = if (Build.VERSION.SDK_INT >= 30) memoryInput() else unlinkedInput(context)
        try {
            var offset = 0
            while (offset < bytes.size) {
                val wrote = Os.write(raw, bytes, offset, bytes.size - offset)
                if (wrote <= 0) throw IOException("PDF preview could not be prepared.")
                offset += wrote
            }
            Os.lseek(raw, 0, OsConstants.SEEK_SET)
            return ParcelFileDescriptor.dup(raw)
        } finally { Os.close(raw) }
    }

    @androidx.annotation.RequiresApi(30)
    private fun memoryInput(): FileDescriptor = Os.memfd_create("ripple-pdf-preview", OsConstants.MFD_CLOEXEC)

    private fun unlinkedInput(context: Context): FileDescriptor {
        val empty = File(context.cacheDir, "ripple-pdf-preview-${UUID.randomUUID()}.tmp")
        val raw = Os.open(empty.absolutePath,
            OsConstants.O_RDWR or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_CLOEXEC, 384)
        try {
            // Fail before writing a single document byte unless the directory entry is gone.
            Os.remove(empty.absolutePath)
            return raw
        } catch (failure: Throwable) {
            Os.close(raw)
            empty.delete() // The exclusively created file is still empty.
            throw failure
        }
    }
}

/** Explicitly opened, ephemeral, one-page preview of the exact attachment already in this card. */
@Composable
internal fun InlinePdfPreview(pdf: LumoPdf, name: String, text: Color,
    owner: LumoConversation?, onClose: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val close by rememberUpdatedState(onClose)
    val controller = remember(pdf, owner) {
        InlinePdfPreviewOwner(ownerAvailable = {
            owner == null || owner.canExportFiles() && runCatching {
                WorkspaceStore.isSelected(WorkspaceStore.bound(owner.context(), owner.workspaceId))
            }.getOrDefault(false)
        }, renderPage = { index, width -> InlinePdfPreviewFiles.render(context.applicationContext, pdf, index, width) },
            discardUnpublished = { bitmap -> if (!bitmap.isRecycled) bitmap.recycle() })
    }
    val renderGeneration = remember(controller) { AtomicLong() }
    var index by remember(controller) { mutableIntStateOf(0) }
    var count by remember(controller) { mutableIntStateOf(0) }
    var frame by remember(controller) { mutableStateOf<Bitmap?>(null) }
    var busy by remember(controller) { mutableStateOf(true) }
    var failed by remember(controller) { mutableStateOf(false) }
    val density = LocalDensity.current
    var measuredWidth by remember(controller) { mutableIntStateOf(0) }
    val width = measuredWidth.coerceIn(0, InlinePdfPreviewSize.MAX_WIDTH)
    DisposableEffect(controller, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) {
                controller.retire(); close()
            }
        }
        lifecycle.addObserver(observer)
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) { controller.retire(); close() }
        onDispose { controller.retire(); lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(controller, owner) {
        if (owner != null) {
            // Closing the conversation clears its observable message list after setting closed.
            // Read only: retirement has no observed-state mutation/feedback loop.
            snapshotFlow { owner.messages.size; controller.mayPublish() }.first { !it }
            controller.retire(); close()
        }
    }
    LaunchedEffect(controller, index, width) {
        if (width == 0) return@LaunchedEffect
        val request = renderGeneration.incrementAndGet()
        fun currentRequest() = renderGeneration.get() == request && controller.mayPublish()
        busy = true; failed = false; frame = null
        try {
            val page = controller.render(index, width)
            currentCoroutineContext().ensureActive()
            if (!currentRequest()) throw CancellationException("PDF preview closed.")
            count = page.count; frame = page.frame
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { if (currentRequest()) failed = true }
        finally { if (currentRequest()) busy = false }
    }
    Column(Modifier.fillMaxWidth().onSizeChanged { measuredWidth = it.width }
        .animateContentSize(animationSpec = if (LocalInterfaceAnimations.current) tween(220) else snap())
        .testTag("local-pdf-preview"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(if (count > 0) "Page ${index + 1} of $count" else "PDF preview",
                Modifier.weight(1f), color = text, style = MaterialTheme.typography.labelLarge)
            TextButton(onClick = { controller.retire(); close() }, modifier = Modifier.testTag("local-pdf-preview-close")) { Text("Close") }
        }
        val bitmap = frame
        val pageHeight = if (bitmap != null) with(density) {
            (measuredWidth.toFloat() * bitmap.height / bitmap.width).toDp()
        }.coerceIn(96.dp, 720.dp) else 200.dp
        Box(Modifier.fillMaxWidth().height(pageHeight).testTag("local-pdf-preview-viewport")
            .then(if (bitmap != null) Modifier.background(Color.White) else Modifier),
            contentAlignment = Alignment.Center) {
            when {
                bitmap != null -> Image(bitmap.asImageBitmap(), "$name, page ${index + 1}",
                    Modifier.fillMaxSize().testTag("local-pdf-preview-page"), contentScale = ContentScale.Fit)
                busy -> if (LocalInterfaceAnimations.current) CircularProgressIndicator(Modifier.size(28.dp))
                    else Text("Loading page…", Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = text.copy(alpha = .76f), style = MaterialTheme.typography.bodySmall)
                failed -> Text("This PDF could not be previewed here. Save or share it to use another viewer.",
                    color = text, style = MaterialTheme.typography.bodySmall)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { index-- }, enabled = !busy && index > 0,
                modifier = Modifier.testTag("local-pdf-preview-previous")) { Text("Previous") }
            TextButton(onClick = { index++ }, enabled = !busy && index + 1 < count,
                modifier = Modifier.testTag("local-pdf-preview-next")) { Text("Next") }
        }
    }
    // Never recycle a bitmap already submitted to Compose's rendering thread. Dropping this
    // one frame reference releases it through normal Bitmap/GC lifetime, including on dispose.
}
