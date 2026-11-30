package com.plasticbuild.ripple

/** Retains an explicit async handoff request without overwriting a newer composer edit. */
internal data class AssistantHandoffDraft(val retained: String, private val afterSuccess: String) {
    fun complete(current: String): String = if (current == retained) afterSuccess else current

    companion object {
        fun capture(original: String, submitted: String, fromSpeech: Boolean): AssistantHandoffDraft {
            val alreadyPresent = original.trim() == submitted.trim()
            val retained = if (alreadyPresent) original else
                listOf(original.trimEnd(), submitted).filter(String::isNotBlank).joinToString("\n")
            // Spoken input is independent of a typed draft, even if their words match.
            // Typed Send normally cleared the draft before its callback; tolerate a
            // caller that still contains the submitted text without duplicating it.
            val restored = if (!fromSpeech && alreadyPresent) "" else original
            return AssistantHandoffDraft(retained, restored)
        }
    }
}
