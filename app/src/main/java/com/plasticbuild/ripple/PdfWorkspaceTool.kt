package com.plasticbuild.ripple

import android.app.Activity
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.plasticbuild.ripple.BuildConfig

/** Fixed local editor routes. No website, document URI or model output is a launch argument. */
internal enum class PdfWorkspace(val title: String, val path: String) {
    EDIT("Annotate PDF", "edit-pdf"), EDIT_TEXT("Edit PDF text", "edit-pdf-text"),
    MERGE("Merge PDFs", "merge-pdf"), SPLIT("Split PDF", "split-pdf"),
    ORGANIZE("Organize PDF pages", "organize-pdf"), COMPRESS("Compress PDF", "compress-pdf");
}

internal enum class PdfWorkspaceStatus { OPENING, READY, FAILED, DISABLED }
internal data class PdfWorkspaceResult(val status: PdfWorkspaceStatus) {
    val opened get() = status == PdfWorkspaceStatus.OPENING
}

/** Dispatch only the latest explicit Send/final dictation, never OCR, history or a model reply. */
internal object PdfWorkspaceTool {
    const val NAME = "Document tools"
    private val polite = Regex("^(?:please|can you|could you|would you|help me(?: to)?)\\s+", RegexOption.IGNORE_CASE)
    private val unsafe = Regex("\\b(?:don't|do not|never|pretend|example|if|unless|when)\\b|[\\r\\n`;]|(?:https?|content|file|intent):|\\bthen\\b|\\band\\s+(?:open|launch|edit|merge|split|send|upload|compress|delete|replace)\\b", RegexOption.IGNORE_CASE)
    private val pdf = Regex("\\bpdfs?\\b", RegexOption.IGNORE_CASE)
    private val command = Regex("^(edit|annotate|highlight|comment on|redact|mark up|merge|combine|split|extract|organize|organise|reorder|rearrange|compress|reduce|delete|remove|change|replace|correct) (.+)$", RegexOption.IGNORE_CASE)

    fun parse(input: String): PdfWorkspace? {
        if (!CoreTestFeatures.documents) return null
        if (input.length !in 1..500 || input.any(Char::isISOControl) || unsafe.containsMatchIn(input) || input.trimStart().firstOrNull() in listOf('"', '“', '‘')) return null
        val value = polite.replaceFirst(input.trim().trimEnd('.', '!', '?'), "").replace(Regex("\\s+"), " ")
        if (Regex("^(?:open|launch|start|use) (?:the )?(?:bento ?pdf|pdf (?:editor|editing workspace|tools?))$", RegexOption.IGNORE_CASE).matches(value)) return PdfWorkspace.EDIT
        val match = command.matchEntire(value) ?: return null
        val target = match.groupValues[2]
        if (!pdf.containsMatchIn(target)) return null
        return when (match.groupValues[1].lowercase(java.util.Locale.ROOT)) {
            "merge", "combine" -> PdfWorkspace.MERGE
            "split", "extract" -> PdfWorkspace.SPLIT
            "organize", "organise", "reorder", "rearrange" -> PdfWorkspace.ORGANIZE
            "delete", "remove" -> if (Regex("\\bpages?\\b", RegexOption.IGNORE_CASE).containsMatchIn(target)) PdfWorkspace.ORGANIZE else null
            "compress" -> PdfWorkspace.COMPRESS
            "reduce" -> if (Regex("\\b(?:size|file size)\\b", RegexOption.IGNORE_CASE).containsMatchIn(target)) PdfWorkspace.COMPRESS else null
            "change", "replace", "correct" -> if (Regex("\\b(?:text|words?|typos?|names?)\\b", RegexOption.IGNORE_CASE).containsMatchIn(target)) PdfWorkspace.EDIT_TEXT else null
            "edit" -> if (Regex("\\b(?:text|words?|typos?)\\b", RegexOption.IGNORE_CASE).containsMatchIn(target)) PdfWorkspace.EDIT_TEXT else PdfWorkspace.EDIT
            else -> PdfWorkspace.EDIT
        }
    }

    fun intent(workspace: PdfWorkspace): Intent = Intent()
        .setClassName(BuildConfig.APPLICATION_ID, OfflinePdfActivity::class.java.name)
        .putExtra(OfflinePdfWorkspace.EXTRA_ROUTE, workspace.path)

    /** Compatibility entry point for old receipts; every destination is now an app-owned local tool. */
    fun browserIntent(context: Context, workspace: PdfWorkspace): Intent {
        return Intent(context, OfflinePdfActivity::class.java).putExtra(OfflinePdfWorkspace.EXTRA_ROUTE, workspace.path)
    }

    private fun activity(context: Context): Activity? {
        var current = context
        repeat(16) {
            if (current is Activity) return current as Activity
            val wrapper = current as? ContextWrapper ?: return null
            val base = wrapper.baseContext
            if (base === current) return null
            current = base
        }
        return null
    }

    fun launch(context: Context, workspace: PdfWorkspace, explicitOnline: Boolean,
        phoneActionsRequired: Boolean = false): PdfWorkspaceResult {
        val host = activity(context) ?: return PdfWorkspaceResult(PdfWorkspaceStatus.FAILED)
        return handoff(host, workspace,
            enabled = true,
            onlineApproved = true,
            enter = { target -> ExternalActivityGuard.begin(host, target) },
            leave = { ExternalActivityGuard.finish(host, it) }, start = host::startActivity,
            resolve = { browserIntent(context, workspace) })
    }

    /** Test injection observes exact intents and lease ownership without opening a website. */
    internal fun handoff(host: Activity, workspace: PdfWorkspace, enabled: Boolean, onlineApproved: Boolean,
        enter: (String?) -> String, leave: (String) -> Unit, start: (Intent) -> Unit,
        resolve: () -> Intent = { intent(workspace) }): PdfWorkspaceResult {
        if (!CoreTestFeatures.documents || !enabled) return PdfWorkspaceResult(PdfWorkspaceStatus.DISABLED)
        if (host.isFinishing || host.isDestroyed || (host is LifecycleOwner && !host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) ||
            (host.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true) return PdfWorkspaceResult(PdfWorkspaceStatus.FAILED)
        var token: String? = null
        return try {
            val destination = resolve()
            check(destination.component?.className == OfflinePdfActivity::class.java.name && destination.data == null)
            token = enter(host.packageName)
            destination.putExtra(OfflinePdfWorkspace.EXTRA_LEASE, token)
            destination.putExtra(OfflinePdfWorkspace.EXTRA_OCR_ENGINE, PdfOcrSettings.selected(host).id)
            start(destination)
            PdfWorkspaceResult(PdfWorkspaceStatus.OPENING)
        } catch (_: ActivityNotFoundException) {
            token?.let(leave); PdfWorkspaceResult(PdfWorkspaceStatus.FAILED)
        } catch (_: Exception) {
            token?.let(leave); PdfWorkspaceResult(PdfWorkspaceStatus.FAILED)
        }
    }

    /** Null leaves unrelated requests with their existing chat/phone action route. */
    fun submitExplicit(context: Context, conversation: LumoConversation, input: String,
        fromSpeech: Boolean = false, phoneActionsRequired: Boolean = false): Boolean? {
        val workspace = parse(input) ?: return null
        if (!conversation.canRecordPdfWorkspaceRequest()) return false
        val result = launch(context, workspace, explicitOnline = !fromSpeech, phoneActionsRequired = phoneActionsRequired)
        return conversation.recordPdfWorkspaceRequest(input, workspace, result)
    }

    fun receipt(workspace: PdfWorkspace, status: PdfWorkspaceStatus): String = when (status) {
        PdfWorkspaceStatus.OPENING -> "Opening ${workspace.title} on this device for your visual selections. Choose your PDF in the tool. No file has been edited yet. For an automatic operation, attach the file here and send the instruction in chat."
        PdfWorkspaceStatus.READY -> "${workspace.title} is ready to open on this device. No file has been edited yet."
        PdfWorkspaceStatus.FAILED -> "${workspace.title} could not open. Return to Ripple and try again with a compatible private browser. No file was changed or uploaded."
        PdfWorkspaceStatus.DISABLED -> "${workspace.title} is unavailable. No file was changed or uploaded."
    }

    /** Cards are reconstructed only from exact app-owned receipts, not arbitrary reply links. */
    fun card(message: LumoMessage): Pair<PdfWorkspace, PdfWorkspaceStatus>? {
        if (message.role != "assistant" || message.attachments.isNotEmpty()) return null
        return PdfWorkspace.entries.firstNotNullOfOrNull { workspace -> PdfWorkspaceStatus.entries.firstOrNull {
            message.text == receipt(workspace, it) && message.displayText == message.text &&
                message.tools == (if (it == PdfWorkspaceStatus.OPENING) listOf(NAME) else emptyList<String>())
        }?.let { workspace to it } }
    }
}
