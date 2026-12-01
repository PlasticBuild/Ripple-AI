package com.plasticbuild.ripple.ui

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.plasticbuild.ripple.LocalVisionRuntime
import com.plasticbuild.ripple.data.BitmapRepository
import com.plasticbuild.ripple.formula.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

private enum class FormulaAction { CHECK, INSTALL, READ, REMOVE }
private class FormulaMemoryUnavailable : java.io.IOException()

/** Explicit optional model setup and a local, capture-owned request; never sends pixels to a server. */
@Composable
internal fun CaptureFormulaDialog(image: Bitmap, area: Rect, onSelectArea: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val alive = remember(image, area) { AtomicBoolean(true) }
    val cancellation = remember(image, area) { AtomicReference<FormulaCancellation?>() }
    var job by remember(image, area) { mutableStateOf<Job?>(null) }
    var busy by remember(image, area) { mutableStateOf(false) }
    var installed by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("Checking formula model…") }
    var error by remember { mutableStateOf<String?>(null) }
    var latex by remember(image, area) { mutableStateOf<String?>(null) }
    DisposableEffect(alive) {
        onDispose { alive.set(false); cancellation.get()?.cancel() }
    }
    fun current() = alive.get() && !image.isRecycled
    fun run(action: FormulaAction) {
        if (busy || !current()) return
        busy = true; error = null
        if (action == FormulaAction.READ) latex = null
        status = when (action) {
            FormulaAction.CHECK -> "Checking formula model…"
            FormulaAction.INSTALL -> "Downloading formula model…"
            FormulaAction.READ -> "Waiting for local compute…"
            FormulaAction.REMOVE -> "Removing formula model…"
        }
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // Created before dispatch so close/cancel also revokes never-started work.
            val cancel = FormulaCancellation(if (action == FormulaAction.INSTALL) 1_200_000 else 120_000)
            cancellation.set(cancel)
            val ownerJob = currentCoroutineContext().job
            val cancelWait = cancel.onCancel { ownerJob.cancel(CancellationException("Formula operation stopped")) }
            if (!current()) cancel.cancel()
            try {
                withContext(Dispatchers.IO) {
                    cancel.check(); ensureActive()
                    val store = FormulaModelStore(context.noBackupFilesDir.toPath())
                    when (action) {
                        FormulaAction.CHECK -> {
                            val ready = store.isInstalled(cancel)
                            ensureActive(); if (current()) { installed = ready; status = if (ready) "Formula model ready" else "Optional model not installed" }
                        }
                        FormulaAction.INSTALL -> {
                            store.install(FormulaDownloader(), cancel, object : FormulaModelStore.Progress {
                                override fun bytes(received: Long, total: Long) {
                                    if (current() && !cancel.isCancelled) status = "Downloading formula model · ${(received * 100 / total.coerceAtLeast(1)).coerceIn(0, 100)}%"
                                }
                                override fun phase(phase: FormulaModelStore.InstallPhase) {
                                    if (current() && !cancel.isCancelled && phase == FormulaModelStore.InstallPhase.VERIFYING) status = "Verifying downloaded model…"
                                }
                            })
                            ensureActive(); if (current()) { installed = true; status = "Formula model ready" }
                        }
                        FormulaAction.REMOVE -> {
                            cancel.check(); store.remove(); ensureActive()
                            if (current()) { installed = false; status = "Formula model removed" }
                        }
                        FormulaAction.READ -> LocalVisionRuntime.withAuxiliaryLocalCompute {
                            cancel.check(); ensureActive()
                            val memory = ActivityManager.MemoryInfo()
                            context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
                            if (memory.lowMemory || memory.availMem < 1024L * 1024 * 1024)
                                throw FormulaMemoryUnavailable()
                            val result = FormulaRecognizer(store).recognize(image, Rect(area), cancel, { current() }, object : FormulaRecognizer.Progress {
                                override fun phase(phase: FormulaRecognizer.Phase) {
                                    if (current() && !cancel.isCancelled) status = when (phase) {
                                        FormulaRecognizer.Phase.VERIFYING_MODEL -> "Checking formula model…"
                                        FormulaRecognizer.Phase.LOADING -> "Loading formula reader…"
                                        FormulaRecognizer.Phase.ENCODING -> "Reading selected formula…"
                                        FormulaRecognizer.Phase.DECODING -> "Writing LaTeX…"
                                    }
                                }
                            })
                            ensureActive(); cancel.check()
                            if (current()) { latex = result.latex; status = "Review the LaTeX against your selection" }
                        }
                    }
                }
            } catch (stopped: CancellationException) {
                if (current()) try { cancel.check() } catch (failure: FormulaFailure) { error = formulaError(failure.code) }
                throw stopped
            }
            catch (failure: FormulaFailure) {
                if (current()) error = formulaError(failure.code)
            } catch (failure: FormulaDownloader.HttpStatus) {
                if (current()) error = "The model server returned ${failure.status}. Try the download again later."
            } catch (_: FormulaMemoryUnavailable) {
                if (current()) error = "Not enough free memory for formula recognition. Close other local work and try again."
            } catch (_: Exception) {
                if (current()) error = "The formula tool couldn't finish. Check available storage and try again."
            } catch (_: LinkageError) {
                if (current()) error = "The formula runtime couldn't load on this device."
            } finally {
                // withContext does not leave until synchronous native code and its cleanup return.
                cancellation.compareAndSet(cancel, null)
                withContext(NonCancellable + Dispatchers.IO) { runCatching { cancelWait.close() }; runCatching { cancel.close() } }
                if (current()) { if (cancel.isCancelled && error == null) status = "Formula work stopped"; busy = false; job = null }
            }
        }
    }
    LaunchedEffect(image, area) { run(FormulaAction.CHECK) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        DialogBackdropBlur()
        Surface(Modifier.fillMaxWidth().padding(16.dp).widthIn(max = 620.dp).heightIn(max = 700.dp), shape = MaterialTheme.shapes.large) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Formula to LaTeX", style = MaterialTheme.typography.titleLarge)
                AcceptedWordImage(image, area)
                Text("Read a selected formula on this device. Check the result before using it.")
                Text(error ?: status, color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    TextButton({ cancellation.get()?.cancel(); job?.cancel(); status = "Stopping…" }) { Text("Stop") }
                } else {
                    if (!installed) {
                        Text("Download the optional Pix2Text formula model (120 MB). The download contains model files; your selected image stays on this device.", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton({ run(FormulaAction.INSTALL) }, Modifier.fillMaxWidth()) { Text("Download model") }
                    } else OutlinedButton({ run(FormulaAction.READ) }, Modifier.fillMaxWidth()) { Text("Read formula") }
                    latex?.let { value ->
                        SelectionContainer { Text(value) }
                        OutlinedButton({
                            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("LaTeX", value))
                            BitmapRepository.acceptCopyText(image)
                        }, Modifier.fillMaxWidth()) { Text("Copy LaTeX") }
                    }
                    TextButton(onSelectArea) { Text("Select another area") }
                    TextButton({ run(FormulaAction.REMOVE) }) { Text("Remove formula model") }
                }
                TextButton(onDismiss) { Text("Close") }
            }
        }
    }
}

private fun formulaError(code: FormulaFailure.Code): String = when (code) {
    FormulaFailure.Code.BUSY -> "The formula model is in use. Wait for that operation to finish and retry."
    FormulaFailure.Code.CANCELLED, FormulaFailure.Code.STALE_OWNER -> "Formula work stopped."
    FormulaFailure.Code.TIMEOUT -> "Formula recognition timed out. Select a single, clear formula and retry."
    FormulaFailure.Code.NOT_INSTALLED -> "Download the formula model first."
    FormulaFailure.Code.INTEGRITY -> "The formula model couldn't be verified. Remove it, then download it again."
    FormulaFailure.Code.STORAGE -> "The formula model couldn't be stored. Check free space and retry."
    FormulaFailure.Code.HTTP -> "The formula model couldn't be downloaded. Check your connection and retry."
    FormulaFailure.Code.TOKEN_LIMIT -> "This formula exceeded the reader's limit. Select a smaller formula and retry."
    FormulaFailure.Code.EMPTY_RESULT -> "No formula was recognized. Select a clear formula and retry."
    FormulaFailure.Code.MODEL_CONTRACT, FormulaFailure.Code.RUNTIME -> "The formula reader couldn't process this selection. Try another area."
}
