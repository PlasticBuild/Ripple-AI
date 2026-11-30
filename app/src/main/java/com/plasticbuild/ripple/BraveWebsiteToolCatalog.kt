package com.plasticbuild.ripple

import android.content.Context
import java.util.Locale
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Whether the visible user turn being sent carries attachments. Installed only by the native chat send.
 * An absent element means unknown, which keeps the full catalog. It grants no upload, tool or consent. */
internal class BraveWebsiteTurnAttachments(val present: Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BraveWebsiteTurnAttachments>
}

/** Describe existing commands only; this catalog is never an execution surface. */
internal object BraveWebsiteToolCatalog {
    internal const val VALIDATION = "Ripple validates the proposed command against its native parser and current enabled tools. Unsupported proposals cannot be run. Request at most one operation; never add device paths, URLs to fetch, settings changes or extra JSON keys."

    fun describe(context: Context, tools: Set<BraveToolName>): String = buildString {
        if (BraveToolName.TEXT in tools) {
            append("Text commands use exactly: local tool <operation> {\"input\":\"full text\",\"options\":{...}}. ")
            append("Supported operations and their optional option names: ")
            append(AssistantLocalUtilities.Operation.entries.joinToString("; ") { it.id + if (it.options.isEmpty()) "" else it.options.joinToString(",", " (", ")") })
            append(". For uppercase, use request=local tool uppercase {\"input\":\"Bonjour, comment allez-vous ?\",\"options\":{}}; replace the input with the actual complete text. Escape this command as a JSON string in ripple_tool.arguments.request.\n")
        }
        if (BraveToolName.PDF in tools) {
            val available = AssistantPdfVisualTools.allTools(context).filter { !it.interactive && it.unavailableReason == null }
            append("Document operation IDs: ").append(available.joinToString(",") { it.id })
            append(". Use a supported explicit document instruction, such as 'extract text from this PDF' or 'rotate this PDF 90 degrees'. Required original files must already be attached in Ripple; do not invent file contents. Interactive editor operations cannot run from a JSON proposal.\n")
        }
        if (BraveToolName.FILE in tools) append("File byte commands: split this binary file into 3 parts; split this file by bytes 1024; join these binary files in order; base64 encode this file; decode this Base64 file; generate a random binary file of 1024 bytes. Existing original attachments stay local.\n")
        if (BraveToolName.IMAGE in tools) {
            append("Image operations: ").append(AssistantImageUtilities.Operation.entries.joinToString(",") { it.name.lowercase(Locale.ROOT) })
            append(". Use complete supported instructions, for example 'rotate this image 90 degrees', 'flip this image horizontally', or 'resize this image to 512 by 512'. Required originals stay in Ripple.\n")
        }
        append(VALIDATION)
    }

    /**
     * Prompt-size choice only. The enabled tool names and the exact ripple_tool shape are always in the
     * prompt header (BraveWebsiteContract.prompt); proposal parsing and native review are unchanged.
     * Detailed operation lists are omitted only when this turn is known to have no attachment and
     * neither the request nor any earlier visible user turn or Brave proposal shows tool intent.
     */
    fun select(context: Context, tools: Set<BraveToolName>, query: String,
        history: List<BraveVisibleMessage>, currentAttachments: Boolean?): String =
        if (needsDetail(query, history, currentAttachments)) describe(context, tools) else VALIDATION

    internal fun needsDetail(query: String, history: List<BraveVisibleMessage>, currentAttachments: Boolean?): Boolean {
        if (currentAttachments != false) return true // Unknown or present: keep the full catalog.
        if (intent(query)) return true
        // Follow-ups may refer to an earlier tool request without naming it again.
        return history.any { message ->
            message.hasAttachments || if (message.role == "user") intent(message.text) else PRIOR_PROPOSAL.containsMatchIn(message.text)
        }
    }

    /** Existing local tool-context selection, plus document and utility vocabulary from the real catalogs. */
    internal fun intent(text: String): Boolean = LocalAssistantCapabilities.needsToolContext(text) ||
        DOCUMENT.containsMatchIn(text) || UTILITY.containsMatchIn(text) || operations.containsMatchIn(text)

    // Superset of AssistantPromptSettings' local document-tool context.
    private val DOCUMENT = Regex("\\b(?:documents?|pdfs?|files?|attach(?:ed|ment|ments)?|convert(?:s|ed|ing)?|conversions?|ocr|pages?)\\b", RegexOption.IGNORE_CASE)
    private val UTILITY = Regex("\\blocal tool\\b|ripple_tool|\\b(?:base64|binary|bytes?|encode[sd]?|decode[sd]?|encoding|decoding|hash(?:es|ed|ing)?|uuids?|passwords?|json|regex|checksums?)\\b", RegexOption.IGNORE_CASE)
    // Assistant text is checked only for the native proposal notice or a raw proposal, never for
    // ordinary words or the appended "Sources from Ask Brave" list.
    private val PRIOR_PROPOSAL = Regex("^(?:Ask Brave|Brave AI) proposed an? \\w+ operation\\b|ripple_tool|\\blocal tool\\b", RegexOption.IGNORE_CASE)
    // Derived from the enums the catalog describes, so new operations are covered without a word list.
    private val operations: Regex by lazy {
        val names = AssistantLocalUtilities.Operation.entries.map { it.id } +
            AssistantImageUtilities.Operation.entries.map { it.name.lowercase(Locale.ROOT) } +
            AssistantFileUtilities.Operation.entries.map { it.name.lowercase(Locale.ROOT) }
        val alternatives = names.distinct().sortedByDescending { it.length }.joinToString("|") { name ->
            name.split('-', '_').joinToString("[ _-]?") { Regex.escape(it) }
        }
        Regex("\\b(?:$alternatives)\\b", RegexOption.IGNORE_CASE)
    }
}
