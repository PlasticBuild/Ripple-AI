package com.plasticbuild.ripple

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.util.UUID

/** Reconstructed from Build 61's bounded queued-message wire and history contracts. */
internal data class QueuedChatMessage(val id: String = UUID.randomUUID().toString(), val text: String,
    val createdAt: Long = ChatMessageTime.now())

internal class QueuedDispatch(val parts: List<QueuedChatMessage>, val queued: List<QueuedChatMessage>,
    val draft: String, val automatic: Boolean) {
    var committed = false
}

internal data class QueuedChatVisibleRow(val ownerId: String, val message: LumoMessage, val partId: String? = null)

internal object ChatQueue {
    const val MAX_MESSAGES = 8
    const val MAX_CHARACTERS = 16_000

    fun joined(parts: List<QueuedChatMessage>): String? {
        if (parts.isEmpty() || parts.size > MAX_MESSAGES || parts.any { it.text.isBlank() || it.text.length > MAX_CHARACTERS } ||
            parts.map { it.id }.toSet().size != parts.size || parts.any { part ->
                !runCatching { UUID.fromString(part.id).toString() == part.id }.getOrDefault(false)
            }) return null
        return parts.joinToString("\n\n") { it.text }.takeIf { it.length <= MAX_CHARACTERS }
    }

    // Called on each edit. Count the two newlines between parts without allocating
    // a second copy of every pending message and the user's draft.
    fun withinCharacters(parts: List<QueuedChatMessage>, draft: String): Boolean {
        var remaining = MAX_CHARACTERS
        for ((index, part) in parts.withIndex()) {
            if (index > 0) remaining -= 2
            if (part.text.length > remaining) return false
            remaining -= part.text.length
        }
        return draft.isBlank() || draft.length <= remaining - (if (parts.isEmpty()) 0 else 2)
    }

    fun valid(message: LumoMessage): Boolean = message.role == "user" && message.attachments.isEmpty() &&
        !message.selectedTextReference && message.taskPlan == null && message.taskPlanTaskId == null &&
        message.id == message.queuedParts.lastOrNull()?.id && joined(message.queuedParts)?.let {
            it == message.text && it == message.displayText
        } == true

    fun rows(messages: List<LumoMessage>): List<QueuedChatVisibleRow> = messages.flatMap { message ->
        if (!valid(message)) listOf(QueuedChatVisibleRow(message.id, message))
        else message.queuedParts.map { part -> QueuedChatVisibleRow(message.id,
            message.copy(id = if (part.id == message.id) message.id else "${message.id}:queued:${part.id}", text = part.text, displayText = part.text, queuedParts = emptyList(), createdAt = part.createdAt), part.id) }
    }

    fun write(writer: JsonWriter, parts: List<QueuedChatMessage>) {
        writer.beginArray()
        parts.forEach {
            writer.beginObject().name("id").value(it.id).name("text").value(it.text)
            ChatMessageTime.write(writer, it.createdAt)
            writer.endObject()
        }
        writer.endArray()
    }

    /** Invalid optional presentation metadata is discarded; it cannot alter original message text. */
    fun read(reader: JsonReader): List<QueuedChatMessage> {
        if (reader.peek() != JsonToken.BEGIN_ARRAY) { reader.skipValue(); return emptyList() }
        val parts = mutableListOf<QueuedChatMessage>()
        var valid = true
        reader.beginArray()
        while (reader.hasNext()) {
            if (parts.size >= MAX_MESSAGES || reader.peek() != JsonToken.BEGIN_OBJECT) { reader.skipValue(); valid = false; continue }
            reader.beginObject()
            val keys = HashSet<String>()
            var id: String? = null; var text: String? = null; var createdAt = 0L
            while (reader.hasNext()) {
                val key = reader.nextName()
                if (key == "createdAt") {
                    val time = ChatMessageTime.read(reader)
                    if (keys.add(key)) createdAt = time
                } else if (!keys.add(key) || key !in setOf("id", "text") || reader.peek() != JsonToken.STRING) {
                    reader.skipValue(); valid = false
                } else if (key == "id") id = reader.nextString() else text = reader.nextString()
            }
            reader.endObject()
            if (id == null || text == null) valid = false else parts += QueuedChatMessage(id, text, createdAt)
        }
        reader.endArray()
        return parts.takeIf { valid && joined(it) != null } ?: emptyList()
    }
}
