package com.plasticbuild.ripple

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal data class AssistantPdfPlan(val steps: List<Step>) {
    data class Step(val tool: String, val params: JSONObject)
    fun json(): JSONObject = JSONObject().put("version", 1).put("steps", JSONArray().apply {
        steps.forEach { put(JSONObject().put("tool", it.tool).put("params", JSONObject(it.params.toString()))) }
    })
}

/** App-owned operation schemas. Only the latest explicit user instruction is a command source. */
internal object AssistantPdfTools {
    const val NAME = "Document tools"
    const val MANIFEST_ASSET = OfflinePdfAssets.ROOT + "assistant-pdf-tools.json"
    sealed interface Decision {
        data object None : Decision
        data class Clarify(val text: String) : Decision
        data class Run(val plan: AssistantPdfPlan) : Decision
        data class Interactive(val selection: AssistantPdfVisualTools.Selection) : Decision
    }
    private data class Quote(val start: Int, val end: Int, val value: String)
    private data class Instruction(val raw: String, val masked: String, val quotes: List<Quote>)
    private fun instruction(raw: String): Instruction? {
        val mask = StringBuilder(raw); val quotes = mutableListOf<Quote>(); var index = 0
        while (index < raw.length) {
            val end = when (raw[index]) {
                '"' -> '"'; '“' -> '”'; '‘' -> '’'
                '\'' -> if (index == 0 || raw[index - 1].isWhitespace() || raw[index - 1] == '=') '\'' else null
                else -> null
            }
            if (end == null) { index++; continue }
            val begin = index++; val value = StringBuilder(); var closed = false
            while (index < raw.length) {
                val char = raw[index++]
                if (char == end) { closed = true; break }
                if (char == '\\' && index < raw.length && raw[index] in setOf(end, '\\')) value.append(raw[index++]) else value.append(char)
            }
            if (!closed) return null
            quotes.add(Quote(begin, index, value.toString()))
            for (position in begin until index) mask.setCharAt(position, ' ')
        }
        return Instruction(raw, mask.toString(), quotes)
    }
    private val polite = Regex("^(?:(?:please|can you|could you|would you|help me(?: to)?|i want you to|i would like you to)\\s+)+", RegexOption.IGNORE_CASE)
    private val rejected = Regex("^(?:do not|don't|never|pretend|example|if|when|what|why|how|tell me|explain)\\b|(?:https?|content|file|intent):|[\\r\\n`;]", RegexOption.IGNORE_CASE)
    private val descriptiveImageReference = Regex("^(?:edit|modify|change|retouch|transform|crop|resize|rotate|blur|sharpen|adjust|invert)\\s+(?:this|the attached|my|the)\\s+(?:image|photo|picture)\\s+(?:is|was|means|refers to)\\s+(?:(?:a|an|the|just|only|merely)\\s+)*(?:command|phrase|example|instruction|tutorial|expression|wording)\\b", RegexOption.IGNORE_CASE)
    private val action = Regex("^(?:convert|compress|reduce|make|turn|export|extract|merge|combine|overlay|split|divide|rotate|reverse|add|insert|apply|remove|strip|delete|flatten|sanitize|sanitise|protect|unlock|decrypt|encrypt|repair|linearize|linearise|deskew|straighten|crop|invert|adjust|change|edit|set|fill|sign|compare|organize|organise|rasterize|rasterise|prepare|create|view|inspect|package|zip|keep|pdf[- ]to|ocr|scan)\\b", RegexOption.IGNORE_CASE)
    private val pageSelector = Regex("\\bpages?\\s+(all|[0-9]+(?:\\s*-\\s*[0-9]+)?(?:\\s*,\\s*[0-9]+(?:\\s*-\\s*[0-9]+)?)*)", RegexOption.IGNORE_CASE)
    private val terminal = setOf("protect-pdf", "pdf-to-jpg", "pdf-to-png", "pdf-to-webp", "pdf-to-svg", "pdf-to-text", "pdf-to-word", "pdf-to-excel", "pdf-to-csv", "pdf-to-markdown", "extract-images", "view-metadata", "page-dimensions", "pdf-to-zip")

    fun requested(text: String, hasFiles: Boolean): Boolean {
        if (!CoreTestFeatures.documents) return false
        val value = polite.replaceFirst(text.trim(), "")
        if (value.length !in 1..2000 || value.firstOrNull() in listOf('"', '“', '‘', '\'')) return false
        val masked = instruction(value)?.masked ?: return false
        if (rejected.containsMatchIn(masked) || Regex("\\b(?:if|unless|pretend)\\b", RegexOption.IGNORE_CASE).containsMatchIn(masked)) return false
        // Describing a command doesn't authorize selecting or processing an attached photo.
        // Quoted document payloads were masked above and keep their normal operation route.
        if (descriptiveImageReference.containsMatchIn(masked)) return false
        val document = Regex("\\b(?:pdfs?|files?|documents?|pages?|word|docx|xlsx|pptx|images?|photos?|tables?|metadata|watermark|bookmarks?)\\b", RegexOption.IGNORE_CASE).containsMatchIn(masked)
        // A previous image reply does not make an ordinary comparison a file command.
        if (!document && Regex("^compare\\b", RegexOption.IGNORE_CASE).containsMatchIn(masked) &&
            !Regex("^compare(?:\\s+(?:(?:both|all)\\s+)?(?:these|those|them))?[.!?]*$", RegexOption.IGNORE_CASE).matches(masked.trim())) return false
        val unrelated = Regex("\\b(?:settings?|models?|assistant|theme|language|alarm|timer)\\b", RegexOption.IGNORE_CASE).containsMatchIn(masked)
        val conversionId = Regex("^[a-z0-9]+-to-(?:pdf|[a-z0-9]+)(?:\\s|$)", RegexOption.IGNORE_CASE).containsMatchIn(masked)
        return (action.containsMatchIn(masked) || conversionId || naturalTextSteps(value) != null) && (document || hasFiles && !unrelated)
    }

    fun decide(context: Context, text: String, sources: List<LumoAttachment>,
        available: (Context) -> Boolean = DocumentToolPack::usable): Decision {
        if (!requested(text, sources.isNotEmpty()) && !AssistantPdfVisualTools.requested(context, text)) return Decision.None
        if (!available(context)) return Decision.Clarify(DocumentToolPack.INSTALL_MESSAGE)
        return try {
            decide(context.assets.open(MANIFEST_ASSET).bufferedReader().use { JSONObject(it.readText()) }, text, sources)
        } catch (_: Exception) { Decision.Clarify("The bundled document tools are unavailable. Your files have not changed.") }
    }

    internal fun decide(manifest: JSONObject, text: String, sources: List<LumoAttachment>): Decision {
        if (manifest.optInt("version") != 1) return Decision.Clarify("This document tool manifest is not supported.")
        when (val opening = AssistantPdfVisualTools.openRequest(manifest, text, sources)) {
            is AssistantPdfVisualTools.Decision.Open -> return Decision.Interactive(opening.selection)
            is AssistantPdfVisualTools.Decision.Clarify -> return Decision.Clarify(opening.text)
            AssistantPdfVisualTools.Decision.None -> Unit
        }
        val catalogInvocation = AssistantPdfVisualTools.invocation(manifest, text)
        if (!requested(text, sources.isNotEmpty()) && catalogInvocation == null) return Decision.None
        val value = polite.replaceFirst(text.trim().trimEnd('.', '!', '?'), "")
        if (sources.isEmpty()) return Decision.Clarify("Attach the file you want me to work on, then tell me the change or output format. I will process it on this device and return the result here.")
        if (sources.size > 6) return Decision.Clarify("Choose up to six files for one document task.")
        val parts = if (catalogInvocation != null) listOf(value) else splitSteps(value)?.flatMap { naturalTextSteps(it) ?: listOf(it) }
        if (parts == null || parts.size !in 1..8 || parts.any(String::isBlank)) return Decision.Clarify("Request up to eight explicit document operations joined with then, keeping quoted text together.")
        val tools = manifest.getJSONArray("tools").let { array -> (0 until array.length()).map { array.getJSONObject(it) } }
        val interactive = manifest.getJSONArray("interactive").let { array -> (0 until array.length()).map { array.getJSONObject(it) } }
        val steps = mutableListOf<AssistantPdfPlan.Step>()
        for ((index, part) in parts.withIndex()) {
            val parsed = instruction(part) ?: return Decision.Clarify("Close the quoted text before starting this task.")
            val invocation = AssistantPdfVisualTools.invocation(manifest, part)
            if (invocation != null && !validCatalogOptions(invocation.options))
                return Decision.Clarify("After the exact tool name, use explicit key=value options. Open separate tools in separate requests.")
            if (!requested(part, true) && invocation == null) return Decision.Clarify("Each document step must be an explicit action. Your files have not changed.")
            if (Regex("\\band\\s+(?:convert|compress|merge|split|delete|remove|rotate|add|extract|encrypt|unlock|send|upload)\\b", RegexOption.IGNORE_CASE).containsMatchIn(parsed.masked)) return Decision.Clarify("Join separate document operations with then, so I can apply them in the intended order.")
            val id = invocation?.id ?: identify(parsed.masked, sources, tools + interactive)
                ?: return Decision.Clarify("Tell me the document operation or output format, for example: compress this PDF, extract its tables, convert it to Word, or make it searchable. For page edits, include the page numbers.")
            val tool = tools.firstOrNull { it.getString("id") == id }
            if (tool == null) {
                val entry = interactive.firstOrNull { it.getString("id") == id }
                if (entry == null) return Decision.Clarify("That document operation is unavailable. Your files have not changed.")
                if (parts.size != 1) return Decision.Clarify("Open a visual document tool as a separate request, then return its exported files before starting another operation.")
                val selected = AssistantPdfVisualTools.catalog(manifest).first { it.id == id }
                return when (val opening = AssistantPdfVisualTools.select(selected, sources)) {
                    is AssistantPdfVisualTools.Decision.Open -> Decision.Interactive(opening.selection)
                    is AssistantPdfVisualTools.Decision.Clarify -> Decision.Clarify(opening.text)
                    AssistantPdfVisualTools.Decision.None -> Decision.None
                }
            }
            if (steps.isEmpty() && tool.optString("input") == "pdf" && sources.any { it.pdf == null })
                return Decision.Clarify("Attach PDF files for ${tool.getString("name")}, or convert the attached documents to PDF first.")
            if (tool.optString("input") == "files" && index != 0) return Decision.Clarify("Convert the original files to PDF first, then request PDF operations.")
            if (id in terminal && index != parts.lastIndex) return Decision.Clarify("Export files or add a password as the last step of the document task.")
            if (id == "overlay-pdf" && steps.isEmpty() && sources.size != 2) return Decision.Clarify("Overlay requires exactly two PDFs in their intended order.")
            val minimum = tool.optInt("requiredInputs", 1)
            if (steps.isEmpty() && sources.size < minimum) return Decision.Clarify("Attach at least $minimum files for ${tool.getString("name")}.")
            val schema = tool.getJSONObject("params")
            val assigned = assignments(parsed) ?: return Decision.Clarify("Use each option once, with a quoted value or key=value.")
            val schemaKeys = schema.keys().asSequence().toList()
            if (assigned.keys.any { key -> schemaKeys.none { it.equals(key, true) } }) return Decision.Clarify("One of the requested document options is not supported. Your files have not changed.")
            val selectedPages = pageSelector.find(parsed.masked)?.groupValues?.get(1)?.replace(" ", "")
            if (selectedPages != null && selectedPages != "all" && !schema.has("pages")) return Decision.Clarify("${tool.getString("name")} applies to the whole document. Extract the selected pages first, or use the page editor; I have not changed your file.")
            val params = JSONObject()
            schema.keys().forEach { key ->
                val field = schema.getJSONObject(key)
                val extracted = parameter(parsed, key, field, assigned)
                if (extracted != null) params.put(key, extracted)
                else if (field.optBoolean("required")) return Decision.Clarify("For ${tool.getString("name")}, include ${label(key)}, for example ${example(key)}. Your file has not changed.")
                else if (field.has("default")) params.put(key, field.get("default"))
            }
            val invalid = validate(params, schema)
            if (invalid != null) return Decision.Clarify(invalid)
            if (id == "crop-pdf" && params.keys().asSequence().none { params.optDouble(it, 0.0) > 0.0 }) return Decision.Clarify("Specify a crop margin in PDF points, for example top=18.")
            if (id == "edit-metadata" && params.keys().asSequence().none { params.optString(it).isNotBlank() }) return Decision.Clarify("Specify metadata to change, for example title=\"Reviewed document\".")
            if (id == "header-footer" && params.keys().asSequence().none { (it.startsWith("header") || it.startsWith("footer")) && params.optString(it).isNotBlank() }) return Decision.Clarify("Specify header or footer text, for example headerCenter=\"Reviewed\".")
            steps.add(AssistantPdfPlan.Step(id, params))
        }
        return Decision.Run(AssistantPdfPlan(steps))
    }

    /** Expand only complete human text requests; every resulting step uses the same schemas. */
    private fun naturalTextSteps(value: String): List<String>? {
        val parsed = instruction(polite.replaceFirst(value.trim().trimEnd('.', '!', '?'), "")) ?: return null
        val reference = "(?:(?:this|the|an?|attached)\\s+)?"
        val patterns = listOf(
            "^scan\\s+${reference}(?:scanned\\s+)?pdf\\s+and\\s+extract\\s+(?:(?:the|its)\\s+)?text\\b" to true,
            "^(?:extract|read)\\s+(?:the\\s+)?text\\s+from\\s+${reference}(?:scanned|image[- ]only)\\s+pdf\\b" to true,
            "^(?:extract|read)\\s+(?:the\\s+)?text\\s+from\\s+${reference}pdf\\b" to false,
        )
        for ((pattern, scanned) in patterns) {
            val match = Regex(pattern, RegexOption.IGNORE_CASE).find(parsed.masked) ?: continue
            val options = parsed.raw.substring(match.range.last + 1).trim()
            // Do not swallow a second action, a page selector or unsupported prose.
            // Closed assignments stay intact for normal duplicate/type/enum/schema checks.
            if (!validCatalogOptions(options)) return null
            val suffix = if (options.isEmpty()) "" else " $options"
            return if (scanned) listOf("ocr this PDF$suffix", "convert this PDF to text")
                else listOf("convert this PDF to text$suffix")
        }
        return null
    }

    private fun identify(input: String, files: List<LumoAttachment>, entries: List<JSONObject>): String? {
        val text = input.lowercase(Locale.ROOT)
        val fixed = listOf(
            "ocr-pdf" to "(?:\\bocr\\b|make.*searchable|recogniz[es].*text|recognis[es].*text)",
            "compress-pdf" to "(?:compress|reduce.*size|make.*smaller)",
            "extract-tables" to "extract.*tables?",
            "merge-pdf" to "(?:merge|combine).*(?:pdfs|files|documents)",
            "rotate-pdf" to "rotate.*(?:page|pdf)",
            "deskew-pdf" to "(?:deskew|straighten).*(?:scan|pdf|page|document)",
            "remove-metadata" to "(?:remove|strip|delete).*metadata",
            "edit-metadata" to "(?:edit|change|set).*metadata",
            "flatten-pdf" to "flatten",
            "sanitize-pdf" to "saniti[sz]e",
            "reverse-pages" to "reverse.*pages?",
            "repair-pdf" to "repair",
            "linearize-pdf" to "lineari[sz]e",
            "protect-pdf" to "(?:protect|encrypt|password.protect)",
            "unlock-pdf" to "(?:unlock|decrypt)",
            "add-watermark" to "(?:add|insert|apply).*watermark",
            "page-numbers" to "(?:add|insert).*page numbers?",
            "header-footer" to "(?:add|insert).*(?:header|footer)",
            "extract-pages" to "(?:extract|keep).*pages?",
            "delete-pages" to "(?:delete|remove).*pages?",
            "split-pdf" to "split",
            "pdf-to-zip" to "(?:zip|package).*pdf",
        )
        val supported = entries.map { it.getString("id") }.toSet()
        // Conversion is matched before broad actions such as "make" or "extract".
        Regex("(?:convert|turn|export|save|pdf).*?(?:to|into|as)\\s+(?:a\\s+)?(pdf/a|pdfa|docx|word|xlsx|excel|csv|json|markdown|md|text|txt|jpe?g|png|webp|bmp|tiff?|svg|cbz|pdf)\\b").find(text)?.groupValues?.get(1)?.let { target ->
            if (target == "pdf") {
                fun family(file: LumoAttachment): String? = when (val ext = file.name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
                    "doc", "docx", "odt", "rtf" -> "word"
                    "xls", "xlsx", "ods", "csv" -> "excel"
                    "ppt", "pptx", "odp" -> "powerpoint"
                    "jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif", "tiff", "tif", "pnm", "pgm", "pbm", "ppm", "pam", "jxr", "jpx", "jp2", "psd" -> "image"
                    "md", "markdown" -> "markdown"; "eml", "msg" -> "email"; "oxps" -> "xps"; "cbr" -> "cbz"
                    else -> ext.takeIf(String::isNotBlank) ?: "image".takeIf { file.images.isNotEmpty() }
                }
                val families = files.map(::family).toSet()
                if (families.size != 1) return null
                return "${families.single()}-to-pdf".takeIf { it in supported }
            }
            val suffix = when (target) { "docx", "word" -> "word"; "xlsx", "excel" -> "excel"; "md" -> "markdown"; "text", "txt" -> "text"; "jpeg" -> "jpg"; "tif" -> "tiff"; "pdf/a", "pdfa" -> "pdfa"; else -> target }
            return "pdf-to-$suffix".takeIf { it in supported }
        }
        // A current explicit action owns its schema before broader catalog-name matches.
        // Anchor it: option keys such as text/color or flatten=true are not operations.
        // Exact Use/Open catalog dispatch has already selected its immutable id above.
        val command = polite.replaceFirst(text.trim(), "")
        fixed.firstOrNull { it.first in supported && Regex("^(?:" + it.second + ")").containsMatchIn(command) }
            ?.let { return it.first }
        entries.sortedByDescending { it.getString("name").length }.forEach { entry ->
            val names = listOf(entry.getString("name"), entry.getString("id").replace('-', ' ')) +
                entry.optJSONArray("aliases")?.let { array -> (0 until array.length()).map(array::getString) }.orEmpty()
            if (names.any { (" " + normalize(text) + " ").contains(" " + normalize(it) + " ") }) return entry.getString("id")
        }
        return fixed.firstOrNull { it.first in supported && Regex(it.second).containsMatchIn(text) }?.first
    }

    private fun assignments(text: Instruction): Map<String, String>? {
        val result = linkedMapOf<String, String>()
        for (match in Regex("\\b([a-z][a-z0-9]*)\\s*=", RegexOption.IGNORE_CASE).findAll(text.masked)) {
            val key = match.groupValues[1].lowercase(Locale.ROOT)
            if (key in result) return null
            var start = text.raw.indexOf('=', match.range.first) + 1
            while (start < text.raw.length && text.raw[start].isWhitespace()) start++
            if (start >= text.raw.length) return null
            val quote = text.quotes.firstOrNull { it.start == start }
            val raw = quote?.value ?: text.raw.substring(start).takeWhile { !it.isWhitespace() }.trimEnd(',')
            if (raw.isEmpty() && quote == null) return null
            result[key] = raw
        }
        return result
    }

    private fun parameter(text: Instruction, key: String, field: JSONObject, assigned: Map<String, String>): Any? {
        var raw = assigned[key.lowercase(Locale.ROOT)]
        if (raw == null) raw = when {
            key == "pages" -> pageSelector.find(text.masked)?.groupValues?.get(1)?.replace(" ", "")
            key == "angle" || key == "rotation" -> Regex("(-?[0-9]{1,3})\\s*(?:degrees?|°)", RegexOption.IGNORE_CASE).find(text.masked)?.groupValues?.get(1)
                ?: when { text.masked.contains("counterclockwise", true) -> "270"; text.masked.contains("clockwise", true) -> "90"; else -> null }
            key.contains("password", true) -> {
                val pattern = if (key == "ownerPassword") Regex("\\bowner\\s+password\\b", RegexOption.IGNORE_CASE) else Regex("\\bpassword\\b", RegexOption.IGNORE_CASE)
                pattern.findAll(text.masked).firstNotNullOfOrNull { match ->
                    val prefix = text.masked.substring(0, match.range.first).trimEnd()
                    if (key != "ownerPassword" && prefix.endsWith("owner", true)) null
                    else text.quotes.firstOrNull { it.start >= match.range.last + 1 && text.raw.substring(match.range.last + 1, it.start).isBlank() }?.value
                }
            }
            key == "text" -> text.quotes.firstOrNull()?.value
            key == "language" -> when {
                text.masked.contains("turkish", true) && text.masked.contains("english", true) -> "eng+tur"
                text.masked.contains("turkish", true) -> "tur"; text.masked.contains("english", true) -> "eng"; else -> null
            }
            key == "position" -> field.optJSONArray("enum")?.let { values -> (0 until values.length()).map { values.getString(it) }
                .sortedByDescending(String::length).firstOrNull { Regex("\\b" + Regex.escape(it).replace("-", "[ -]") + "\\b", RegexOption.IGNORE_CASE).containsMatchIn(text.masked) } }
            key == "removeMetadata" && Regex("\\b(?:keep|preserve|retain)\\s+(?:the\\s+)?metadata\\b", RegexOption.IGNORE_CASE).containsMatchIn(text.masked) -> "false"
            else -> null
        }
        if (raw == null) return null
        return when (field.getString("type")) {
            "number" -> raw.toDoubleOrNull()?.let { if (key == "angle" && field.optJSONArray("enum") != null) ((it % 360) + 360) % 360 else it } ?: raw
            "boolean" -> when (raw.lowercase(Locale.ROOT)) { "true", "yes", "on" -> true; "false", "no", "off" -> false; else -> raw }
            else -> raw
        }
    }
    internal fun validate(params: JSONObject, schema: JSONObject): String? {
        for (key in schema.keys()) if (schema.getJSONObject(key).optBoolean("required") && (!params.has(key) || params.opt(key) is String && params.getString(key).isBlank())) return "Include ${label(key)} for this operation."
        for (key in params.keys()) {
            if (!schema.has(key)) return "The requested document option is not supported."
            val rule = schema.getJSONObject(key); val value = params.get(key)
            val valid = when (rule.getString("type")) {
                "number" -> value is Number && value.toDouble().isFinite() && value.toDouble() >= rule.optDouble("minimum", -1e9) && value.toDouble() <= rule.optDouble("maximum", 1e9)
                "boolean" -> value is Boolean
                "string" -> value is String && value.length <= 1024 && value.none { it.isISOControl() && it !in "\t\r\n" } && (!rule.optBoolean("required") || value.isNotBlank())
                else -> false
            }
            val choices = rule.optJSONArray("enum")
            val choice = choices == null || (0 until choices.length()).any { index -> val allowed = choices.get(index)
                if (allowed is Number && value is Number) allowed.toDouble() == value.toDouble() else allowed == value }
            if (!valid || !choice) return "Choose a valid ${label(key)} for this operation."
            if (value is Number && key in setOf("count", "afterPage", "rows", "cols", "pagesPerSheet", "fontFamily", "dpi", "rasterizeDpi", "processingDpi", "dpiTarget", "dpiThreshold") && value.toDouble() % 1 != 0.0) return "Use a whole number for ${label(key)}."
            if (value is String && key.contains("color", true) && !Regex("#[0-9a-f]{6}", RegexOption.IGNORE_CASE).matches(value)) return "Use a six digit color for ${label(key)}."
            if (value is String && key == "pages" && value != "" && value != "all" && !Regex("[0-9]+(?:-[0-9]+)?(?:\\s*,\\s*[0-9]+(?:-[0-9]+)?)*").matches(value)) return "Include a valid page range, for example pages 1-3."
            if (value is String && key.contains("password", true) && value.length > 256) return "Use a password of at most 256 characters."
        }
        return null
    }
    private fun normalize(value: String) = value.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), " ").trim()
    private fun validCatalogOptions(value: String): Boolean {
        if (value.isBlank()) return true
        val parsed = instruction(value) ?: return false
        val masked = StringBuilder(parsed.masked)
        for (quote in parsed.quotes) {
            masked.setCharAt(quote.start, 'x')
            for (index in quote.start + 1 until quote.end) masked.setCharAt(index, ' ')
        }
        // All outside-payload characters must belong to explicit assignments. A second
        // action after a valid option cannot be silently discarded by catalog dispatch.
        val field = Regex("[a-z][a-z0-9]*\\s*=\\s*[^\\s]+", RegexOption.IGNORE_CASE)
        var end = 0
        for (match in field.findAll(masked)) {
            if (masked.substring(end, match.range.first).isNotBlank()) return false
            end = match.range.last + 1
        }
        return end > 0 && masked.substring(end).isBlank()
    }
    private fun label(value: String) = value.replace(Regex("([a-z])([A-Z])"), "$1 $2").lowercase(Locale.ROOT)
    private fun example(key: String) = when {
        key.contains("password", true) -> "password \"your chosen password\""
        key.contains("page", true) -> "pages 1-3"
        key.contains("text", true) -> "text \"Reviewed\""
        else -> "$key=your-value"
    }
    internal fun splitSteps(value: String): List<String>? {
        val parsed = instruction(value) ?: return null
        val result = mutableListOf<String>(); var start = 0
        for (match in Regex("\\s+(?:and\\s+then|then)\\s+", RegexOption.IGNORE_CASE).findAll(value)) {
            if (parsed.quotes.any { match.range.first >= it.start && match.range.first < it.end || match.range.last >= it.start && match.range.last < it.end }) continue
            result.add(value.substring(start, match.range.first).trim()); start = match.range.last + 1
        }
        result.add(value.substring(start).trim()); return result
    }
}
