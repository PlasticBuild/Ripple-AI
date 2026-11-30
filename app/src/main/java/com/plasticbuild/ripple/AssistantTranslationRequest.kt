package com.plasticbuild.ripple

import com.google.mlkit.nl.translate.TranslateLanguage
import java.util.Locale

/** Only a complete, current typed Send or final dictation is a tool command. */
internal data class AssistantTranslationRequest(val text: String, val target: String, val source: String? = null) {
    sealed interface Decision {
        data object None : Decision
        data class Clarify(val message: String) : Decision
        data class Translate(val request: AssistantTranslationRequest) : Decision
    }

    companion object {
        const val MAX_TEXT = 512
        private val polite = Regex("^(?:please|can you|could you|would you)\\s+", RegexOption.IGNORE_CASE)
        private val say = Regex("^(?:how (?:do|would) (?:you|i) say|how to say|say|what is)\\s+(.+?)\\s+in\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val translate = Regex("^translate(?: the (?:word|phrase|text))?\\s+(.+?)\\s+(?:from\\s+([\\p{L} -]{2,40})\\s+)?(?:to|into)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val action = Regex("^(?:how (?:do|would) (?:you|i) say|how to say|translate)\\b", RegexOption.IGNORE_CASE)
        private val reference = Regex("^translate\\s+(?:(?:text|words) on )?(?:this|my|the|current) (?:screen|pdf|document|photo|image|attachment)\\b", RegexOption.IGNORE_CASE)
        private val extra = Regex("\\b(?:then|unless|and (?:delete|send|open|call|search|translate)|using|with (?:a|an|the|model|provider|api))\\b", RegexOption.IGNORE_CASE)
        private val languages by lazy {
            buildMap {
                TranslateLanguage.getAllLanguages().forEach { tag ->
                    val canonical = TranslateLanguage.fromLanguageTag(tag) ?: return@forEach
                    put(canonical.lowercase(Locale.ROOT), canonical)
                    put(Locale(canonical).getDisplayLanguage(Locale.ENGLISH).lowercase(Locale.ROOT), canonical)
                    put(Locale(canonical).getDisplayLanguage(Locale(canonical)).lowercase(Locale.ROOT), canonical)
                }
                put("mandarin", "zh"); put("chinese simplified", "zh"); put("simplified chinese", "zh")
            }
        }
        fun languageName(tag: String): String = Locale(tag).getDisplayLanguage(Locale.ENGLISH)

        fun decide(raw: String): Decision {
            if (raw.length !in 1..(MAX_TEXT + 160) || raw.any(Char::isISOControl)) return if (action.containsMatchIn(polite.replaceFirst(raw.take(80).trimStart(), "")))
                Decision.Clarify("Translate one text of up to $MAX_TEXT characters on one line.") else Decision.None
            val command = polite.replaceFirst(raw.trim(), "").trimEnd('?', '.', '!').trim()
            // References belong to existing capture/document paths; this tool consumes only literal submitted text.
            if (reference.containsMatchIn(command)) return Decision.None
            val spoken = say.matchEntire(command)
            val translated = translate.matchEntire(command)
            if (spoken == null && translated == null) return if (action.containsMatchIn(command))
                Decision.Clarify("Say ‘translate vegetable to Turkish’ or include ‘from English to Turkish’. Translate one short text at a time.") else Decision.None
            val payload = (spoken?.groupValues?.get(1) ?: translated!!.groupValues[1]).trim()
            val targetName = (spoken?.groupValues?.get(2) ?: translated!!.groupValues[3]).trim().lowercase(Locale.ROOT)
            val sourceName = translated?.groupValues?.get(2)?.trim()?.takeIf(String::isNotEmpty)?.lowercase(Locale.ROOT)
            val target = languages[targetName] ?: return if (command.startsWith("what is ", ignoreCase = true)) {
                // An ordinary question may contain "in" without asking for translation.
                Decision.None
            } else Decision.Clarify("Choose an on-device translation language, for example Turkish, English or French.")
            val source = sourceName?.let { languages[it] ?: return Decision.Clarify("That source language is not supported by the on-device translator.") }
            val pairs = mapOf('"' to '"', '\'' to '\'', '“' to '”', '‘' to '’')
            val close = pairs[payload.firstOrNull()]
            val quoted = close != null && payload.length >= 2 && payload.last() == close
            if (close != null && !quoted) return Decision.Clarify("Close the quotation around the text to translate.")
            val text = if (quoted) payload.substring(1, payload.lastIndex) else payload
            if (text.isBlank() || text.length > MAX_TEXT || (!quoted && (text.contains(';') || extra.containsMatchIn(text))))
                return Decision.Clarify("Translate one text of up to $MAX_TEXT characters. Put literal instructions in quotes; send other actions separately.")
            return Decision.Translate(AssistantTranslationRequest(text, target, source))
        }
    }
}
