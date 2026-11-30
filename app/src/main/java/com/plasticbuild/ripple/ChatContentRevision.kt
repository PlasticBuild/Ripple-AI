package com.plasticbuild.ripple

/**
 * Main-thread session bookkeeping. A read/refresh is not a conversation edit.
 * Only immutable values are kept: no Bitmaps, JPEG decoding/hashing, disk or clock work.
 */
internal class ChatContentRevision(initialUpdatedAt: Long) {
    private data class Image(val jpeg: String)
    private data class Pdf(val id: String, val size: Int)
    private data class Document(val id: String, val size: Int, val mime: String)
    private data class Attachment(val name: String, val text: String?, val images: List<Image>, val pdf: Pdf?, val document: Document?)
    private data class Message(val id: String, val role: String, val text: String,
        val displayText: String?, val attachments: List<Attachment>, val tools: List<String>, val request: ChatRequestState?,
        val selectedTextReference: Boolean, val taskPlan: LocalTaskPlan?, val taskPlanTaskId: String?,
        val responseRegeneration: Boolean, val replySource: ReplySource?, val queuedParts: List<QueuedChatMessage>, val createdAt: Long)
    private data class Content(val messages: List<Message>, val draft: String, val provider: String, val origin: String, val draftAttachments: List<Attachment>)

    private var content: Content? = null
    private var updatedAt = initialUpdatedAt
    private var durableUpdatedAt = Long.MIN_VALUE

    fun restore(record: StoredLumoChat, durable: Boolean) {
        content = Content(messageRows(record.messages, null), record.draft, record.provider, record.origin, attachmentRows(record.draftAttachments, null))
        updatedAt = record.updatedAt
        durableUpdatedAt = if (durable) record.updatedAt else Long.MIN_VALUE
    }

    fun version(messages: List<LumoMessage>, draft: String, provider: String, origin: String, now: Long, draftAttachments: List<LumoAttachment> = emptyList()): Long {
        val previous = content
        val rows = messageRows(messages, previous?.messages)
        val pending = attachmentRows(draftAttachments, previous?.draftAttachments)
        if (previous == null || rows !== previous.messages || draft != previous.draft || provider != previous.provider || origin != previous.origin || pending !== previous.draftAttachments) {
            content = Content(rows, draft, provider, origin, pending)
            updatedAt = maxOf(now, updatedAt + 1L)
        }
        return updatedAt
    }

    fun needsSave(version: Long) = version > durableUpdatedAt

    /** A failed/cancelled write must never call this. Older completions cannot mark a newer edit saved. */
    fun committed(version: Long) { durableUpdatedAt = maxOf(durableUpdatedAt, version) }

    // Source List is a read-only interface, not an ownership guarantee. Compare by
    // value every time; never cache source message/list references or UI bitmaps.
    private fun messageRows(source: List<LumoMessage>, previous: List<Message>?): List<Message> {
        var changed: ArrayList<Message>? = null
        var i = 0
        while (i < source.size) {
            val old = previous?.getOrNull(i)
            val next = if (old != null && same(old, source[i])) old else snapshot(source[i], old)
            if (next !== old && changed == null) changed = prefix(previous, i, source.size)
            changed?.add(next)
            i++
        }
        return changed ?: if (previous != null && previous.size == source.size) previous else prefix(previous, i, i)
    }

    private fun same(old: Message, value: LumoMessage) = old.id == value.id && old.role == value.role && old.text == value.text &&
        old.displayText == value.displayText && sameAttachments(old.attachments, value.attachments) && sameValues(old.tools, value.tools) &&
        sameRequest(old.request, value.request) && old.selectedTextReference == value.selectedTextReference && samePlan(old.taskPlan, value.taskPlan) &&
        old.taskPlanTaskId == value.taskPlanTaskId && old.responseRegeneration == value.responseRegeneration && old.replySource == value.replySource &&
        sameValues(old.queuedParts, value.queuedParts) && old.createdAt == value.createdAt

    private fun snapshot(value: LumoMessage, old: Message?): Message = Message(value.id, value.role, value.text, value.displayText,
        attachmentRows(value.attachments, old?.attachments),
        if (old != null && sameValues(old.tools, value.tools)) old.tools else value.tools.toList(),
        if (old != null && sameRequest(old.request, value.request)) old.request else value.request?.let { it.copy(events = it.events.toList()) },
        value.selectedTextReference,
        if (old != null && samePlan(old.taskPlan, value.taskPlan)) old.taskPlan else value.taskPlan?.let { it.copy(tasks = it.tasks.toList()) },
        value.taskPlanTaskId, value.responseRegeneration, value.replySource,
        if (old != null && sameValues(old.queuedParts, value.queuedParts)) old.queuedParts else value.queuedParts.toList(), value.createdAt)

    private fun sameAttachments(old: List<Attachment>, values: List<LumoAttachment>): Boolean {
        if (old.size != values.size) return false
        var i = 0
        while (i < old.size) { if (!same(old[i], values[i])) return false; i++ }
        return true
    }
    private fun same(old: Attachment, value: LumoAttachment) = old.name == value.name && old.text == value.text &&
        sameImages(old.images, value.images) && samePdf(old.pdf, value.pdf) && sameDocument(old.document, value.document)
    private fun samePdf(old: Pdf?, value: LumoPdf?) =
        if (old == null || value == null) old == null && value == null else old.id == value.id && old.size == value.size
    private fun sameDocument(old: Document?, value: LumoDocument?) =
        if (old == null || value == null) old == null && value == null else old.id == value.id && old.size == value.size && old.mime == value.mime

    private fun attachmentRows(source: List<LumoAttachment>, previous: List<Attachment>?): List<Attachment> {
        var changed: ArrayList<Attachment>? = null
        var i = 0
        while (i < source.size) {
            val old = previous?.getOrNull(i)
            val value = source[i]
            val next = if (old != null && same(old, value)) old else Attachment(value.name, value.text,
                imageRows(value.images, old?.images),
                if (old != null && samePdf(old.pdf, value.pdf)) old.pdf else value.pdf?.let { Pdf(it.id, it.size) },
                if (old != null && sameDocument(old.document, value.document)) old.document else value.document?.let { Document(it.id, it.size, it.mime) })
            if (next !== old && changed == null) changed = prefix(previous, i, source.size)
            changed?.add(next)
            i++
        }
        return changed ?: if (previous != null && previous.size == source.size) previous else prefix(previous, i, i)
    }

    private fun sameImages(old: List<Image>, values: List<LumoImage>): Boolean {
        if (old.size != values.size) return false
        var i = 0
        while (i < old.size) { if (old[i].jpeg != values[i].jpeg) return false; i++ }
        return true
    }
    private fun imageRows(source: List<LumoImage>, previous: List<Image>?): List<Image> {
        var changed: ArrayList<Image>? = null
        var i = 0
        while (i < source.size) {
            val old = previous?.getOrNull(i)
            val next = if (old != null && old.jpeg == source[i].jpeg) old else Image(source[i].jpeg)
            if (next !== old && changed == null) changed = prefix(previous, i, source.size)
            changed?.add(next)
            i++
        }
        return changed ?: if (previous != null && previous.size == source.size) previous else prefix(previous, i, i)
    }

    private fun sameRequest(old: ChatRequestState?, value: ChatRequestState?): Boolean =
        if (old == null || value == null) old == null && value == null else old.id == value.id && old.phase == value.phase &&
            old.continuationPause == value.continuationPause && sameValues(old.events, value.events)
    private fun samePlan(old: LocalTaskPlan?, value: LocalTaskPlan?): Boolean =
        if (old == null || value == null) old == null && value == null else old.id == value.id && old.workspaceId == value.workspaceId &&
            old.chatId == value.chatId && old.requestMessageId == value.requestMessageId && old.revision == value.revision &&
            old.paused == value.paused && old.awaitingForegroundAfter == value.awaitingForegroundAfter && sameValues(old.tasks, value.tasks)
    private fun <T> sameValues(old: List<T>, values: List<T>): Boolean {
        if (old.size != values.size) return false
        var i = 0
        while (i < old.size) { if (old[i] != values[i]) return false; i++ }
        return true
    }
    private fun <T> prefix(source: List<T>?, count: Int, capacity: Int): ArrayList<T> {
        val result = ArrayList<T>(capacity)
        var i = 0
        while (i < count) { result.add(checkNotNull(source)[i]); i++ }
        return result
    }
}
