package com.plasticbuild.ripple

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

internal enum class ToolPhase { STARTED, SUCCEEDED, FAILED, CANCELLED }
internal data class ToolEvent(val name: String, val phase: ToolPhase) {
    fun valid() = name.length in 1..80 && name == name.trim() && name.none(Char::isISOControl)
}

/** Metadata only: tool output, hidden prompts, URLs and location never enter this record. */
internal object ToolLifecycle {
    suspend fun <T> run(name: String, event: suspend (ToolEvent) -> Unit, action: suspend () -> T): T {
        require(ToolEvent(name, ToolPhase.STARTED).valid())
        event(ToolEvent(name, ToolPhase.STARTED))
        return try {
            val result = action()
            event(ToolEvent(name, ToolPhase.SUCCEEDED))
            result
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { event(ToolEvent(name, ToolPhase.CANCELLED)) }
            throw cancelled
        } catch (failure: Throwable) {
            event(ToolEvent(name, ToolPhase.FAILED))
            throw failure
        }
    }
}

internal enum class RequestPhase { RUNNING, COMPLETED, FAILED, INTERRUPTED }
internal data class ChatRequestState(
    val id: String = UUID.randomUUID().toString(),
    val phase: RequestPhase = RequestPhase.RUNNING,
    val events: List<ToolEvent> = emptyList(),
    val continuationPause: AssistantContinuationPause? = null,
) {
    fun valid() = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false) &&
        events.size <= MAX_EVENTS && events.all(ToolEvent::valid)
    fun withEvent(event: ToolEvent) = copy(events = (events + event).takeLast(MAX_EVENTS))
    fun interrupted() = copy(phase = RequestPhase.INTERRUPTED,
        events = events + events.filter { start -> start.phase == ToolPhase.STARTED &&
            events.lastOrNull { it.name == start.name }?.phase == ToolPhase.STARTED }
            .distinctBy { it.name }.map { it.copy(phase = ToolPhase.CANCELLED) }).let {
        it.copy(events = it.events.takeLast(MAX_EVENTS))
    }
    companion object { const val MAX_EVENTS = 24 }
}

internal object ChatRequestCodec {
    fun write(writer: JsonWriter, request: ChatRequestState?) {
        if (request == null) { writer.nullValue(); return }
        if (!request.valid()) throw IOException("Invalid request status.")
        writer.beginObject().name("id").value(request.id).name("phase").value(request.phase.name)
            .name("events").beginArray()
        request.events.forEach { writer.beginObject().name("name").value(it.name)
            .name("phase").value(it.phase.name).endObject() }
        writer.endArray()
        request.continuationPause?.let { writer.name("continuationPause").value(it.name) }
        writer.endObject()
    }
    fun read(reader: JsonReader): ChatRequestState? {
        if (reader.peek() == com.google.gson.stream.JsonToken.NULL) { reader.nextNull(); return null }
        var id = ""; var phase: RequestPhase? = null
        var continuationPause: AssistantContinuationPause? = null
        val events = mutableListOf<ToolEvent>()
        reader.beginObject()
        while (reader.hasNext()) when (reader.nextName()) {
            "id" -> id = reader.nextString()
            "phase" -> phase = RequestPhase.valueOf(reader.nextString())
            "continuationPause" -> continuationPause = AssistantContinuationPause.valueOf(reader.nextString())
            "events" -> {
                reader.beginArray()
                while (reader.hasNext()) {
                    if (events.size >= ChatRequestState.MAX_EVENTS) throw IOException("Too many tool statuses.")
                    var name = ""; var state: ToolPhase? = null
                    reader.beginObject()
                    while (reader.hasNext()) when (reader.nextName()) {
                        "name" -> name = reader.nextString()
                        "phase" -> state = ToolPhase.valueOf(reader.nextString())
                        else -> reader.skipValue()
                    }
                    reader.endObject()
                    events += ToolEvent(name, state ?: throw IOException("Missing tool status."))
                }
                reader.endArray()
            }
            else -> reader.skipValue()
        }
        reader.endObject()
        return ChatRequestState(id, phase ?: throw IOException("Missing request status."), events, continuationPause)
            .also { if (!it.valid()) throw IOException("Invalid request status.") }
    }
}
