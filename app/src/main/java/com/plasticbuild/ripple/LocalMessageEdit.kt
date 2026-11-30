package com.plasticbuild.ripple

import java.util.UUID

/** Exact user-owned edit selection. No provider request, launch, or second text journal. */
internal object LocalMessageEdit {
    const val REGENERATION_INSTRUCTION = "Answer the revised latest user message using only the preceding conversation supplied in this request. Later turns from the previous version have been omitted and are not context for this answer. This is a response regeneration, not authorization to repeat phone actions."
    const val NEW_ACTION_NOTICE = "Editing doesn't repeat phone actions or setting changes. Cancel editing and send a separate new request for that action. Local PDF edits and read-only questions can be regenerated here."
    private val settingChange = Regex("^(?:(?:please|could you|can you|would you|i want you to)\\s+)?(?:set|change|switch|turn|enable|disable|use|make|stop|unload)\\b", RegexOption.IGNORE_CASE)
    data class Selection(val token: String = UUID.randomUUID().toString(), val messageId: String,
                         val original: List<LumoMessage>, val originalDraft: String,
                         val index: Int, val older: Boolean,
                         val archiveId: String = UUID.randomUUID().toString())
    fun select(history: List<LumoMessage>, id: String, draft: String): Selection? {
        val index = history.indexOfFirst { it.id == id }
        val message = history.getOrNull(index) ?: return null
        if (message.role != "user" || message.taskPlanTaskId != null ||
            message.displayText.isNullOrBlank() && message.attachments.isEmpty() || history.size > 80) return null
        return Selection(messageId = id, original = history.toList(), originalDraft = draft,
            index = index, older = index < history.indexOfLast { it.role == "user" })
    }
    /** Preview bitmaps are presentation, not saved edit identity. */
    fun encoded(history: List<LumoMessage>) = history.map { message -> message.copy(attachments = message.attachments.map { file ->
        file.copy(images = file.images.map { it.copy(preview = null) })
    }) }
    fun matches(selection: Selection, history: List<LumoMessage>) = encoded(selection.original) == encoded(history)
    fun prefix(selection: Selection) = selection.original.take(selection.index)
    fun revised(selection: Selection, text: String): LumoMessage {
        require(text.length in 1..16000 && text.isNotBlank())
        val old = selection.original[selection.index]
        val reference = SelectedTextSearch.isReference(old)
        return old.copy(text = if (reference) SelectedTextSearch.task(text) else text, displayText = text,
            request = ChatRequestState(), taskPlan = null, taskPlanTaskId = null, responseRegeneration = true)
    }
    fun requiresNewAction(text: String, reference: Boolean): Boolean {
        if (reference) return false
        if (AssistantCalendarRequest.parse(text) != null || AssistantPhoneActions.parse(text) != null || LocalSettingsAssistant.isSettingsRequest(text) && settingChange.containsMatchIn(text)) return true
        val split = LocalTaskSplitter.split(text, true, true)
        return split is LocalTaskSplit.Tasks && split.spans.any { requiresNewAction(text.substring(it), false) }
    }
    /** Archive keeps all receipts and exact text; plan identity is rebound to its saved branch. */
    fun archive(history: List<LumoMessage>, branchId: String) = encoded(history).map { message ->
        message.copy(taskPlan = message.taskPlan?.copy(chatId = branchId, paused = true, awaitingForegroundAfter = null))
    }
}
