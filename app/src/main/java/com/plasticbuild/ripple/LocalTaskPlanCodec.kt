package com.plasticbuild.ripple

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.io.IOException

/** Optional existing-message metadata. No separate text/history store is introduced. */
internal object LocalTaskPlanCodec {
    fun write(writer: JsonWriter, plan: LocalTaskPlan?, validClock: (LocalTaskKind, String) -> Boolean) {
        if (plan == null) { writer.nullValue(); return }
        validate(plan, validClock)
        writer.beginObject().name("schema").value(1).name("id").value(plan.id)
            .name("workspaceId").value(plan.workspaceId).name("chatId").value(plan.chatId)
            .name("requestMessageId").value(plan.requestMessageId).name("revision").value(plan.revision)
            .name("paused").value(plan.paused).name("awaitingForegroundAfter").value(plan.awaitingForegroundAfter)
            .name("tasks").beginArray()
        plan.tasks.forEach { task ->
            writer.beginObject().name("id").value(task.id).name("original")
            writeSpan(writer, task.original)
            writer.name("kind").value(task.kind.name).name("status").value(task.status.name)
                .name("clarification")
            task.clarification?.let { writeSpan(writer, it) } ?: writer.nullValue()
            writer.name("token").value(task.token).name("detail").value(task.detail)
                .name("retryable").value(task.retryable).name("clockBinding").value(task.clockBinding).endObject()
        }
        writer.endArray().endObject()
    }

    fun read(reader: JsonReader, validClock: (LocalTaskKind, String) -> Boolean): LocalTaskPlan? {
        if (reader.peek() == JsonToken.NULL) { reader.nextNull(); return null }
        var schema = 0; var id = ""; var owner = ""; var chat = ""; var message = ""
        var revision = -1L; var paused = true; var foreground: Long? = null
        val tasks = mutableListOf<LocalTask>()
        reader.beginObject()
        while (reader.hasNext()) when (reader.nextName()) {
            "schema" -> schema = reader.nextInt()
            "id" -> id = string(reader, 80)
            "workspaceId" -> owner = string(reader, 80)
            "chatId" -> chat = string(reader, 80)
            "requestMessageId" -> message = string(reader, 80)
            "revision" -> revision = reader.nextLong()
            "paused" -> paused = reader.nextBoolean()
            "awaitingForegroundAfter" -> foreground = if (reader.peek() == JsonToken.NULL) {
                reader.nextNull(); null
            } else reader.nextLong()
            "tasks" -> {
                reader.beginArray()
                while (reader.hasNext()) {
                    if (tasks.size >= LocalTaskSplitter.MAX_TASKS) throw IOException("Too many planned tasks.")
                    tasks += readTask(reader)
                }
                reader.endArray()
            }
            else -> reader.skipValue()
        }
        reader.endObject()
        if (schema != 1) throw IOException("Unsupported task plan.")
        return LocalTaskPlan(id, owner, chat, message, tasks, revision, paused, foreground)
            .also { validate(it, validClock) }
    }

    private fun validate(plan: LocalTaskPlan, validClock: (LocalTaskKind, String) -> Boolean) {
        if (!plan.valid() || plan.tasks.any { task -> task.clockBinding?.let { !validClock(task.kind, it) } == true })
            throw IOException("Invalid task plan.")
    }
    private fun writeSpan(writer: JsonWriter, span: LocalTaskSpan) {
        writer.beginObject().name("messageId").value(span.messageId).name("start").value(span.start)
            .name("end").value(span.end).name("sentAtEpochMillis").value(span.sentAtEpochMillis)
            .name("zoneId").value(span.zoneId).endObject()
    }
    private fun readSpan(reader: JsonReader): LocalTaskSpan {
        var message = ""; var start = -1; var end = -1; var time = 0L; var zone = ""
        reader.beginObject()
        while (reader.hasNext()) when (reader.nextName()) {
            "messageId" -> message = string(reader, 80)
            "start" -> start = reader.nextInt()
            "end" -> end = reader.nextInt()
            "sentAtEpochMillis" -> time = reader.nextLong()
            "zoneId" -> zone = string(reader, 100)
            else -> reader.skipValue()
        }
        reader.endObject()
        return LocalTaskSpan(message, start, end, time, zone)
    }
    private fun readTask(reader: JsonReader): LocalTask {
        var id = ""; var original: LocalTaskSpan? = null; var kind: LocalTaskKind? = null
        var status: LocalTaskStatus? = null; var clarification: LocalTaskSpan? = null
        var token: String? = null; var detail: String? = null; var retryable = false; var binding: String? = null
        reader.beginObject()
        while (reader.hasNext()) when (reader.nextName()) {
            "id" -> id = string(reader, 80)
            "original" -> original = readSpan(reader)
            "kind" -> kind = LocalTaskKind.valueOf(string(reader, 30))
            "status" -> status = LocalTaskStatus.valueOf(string(reader, 30))
            "clarification" -> clarification = if (reader.peek() == JsonToken.NULL) {
                reader.nextNull(); null
            } else readSpan(reader)
            "token" -> token = nullableString(reader, 80)
            "detail" -> detail = nullableString(reader, 600)
            "retryable" -> retryable = reader.nextBoolean()
            "clockBinding" -> binding = nullableString(reader, 4096)
            else -> reader.skipValue()
        }
        reader.endObject()
        return LocalTask(id, original ?: throw IOException("Missing task span."),
            kind ?: throw IOException("Missing task kind."), status ?: throw IOException("Missing task status."),
            clarification, token, detail, retryable, binding)
    }
    private fun string(reader: JsonReader, max: Int) = reader.nextString().also {
        if (it.length > max) throw IOException("Task metadata is too long.")
    }
    private fun nullableString(reader: JsonReader, max: Int): String? =
        if (reader.peek() == JsonToken.NULL) { reader.nextNull(); null } else string(reader, max)
}
