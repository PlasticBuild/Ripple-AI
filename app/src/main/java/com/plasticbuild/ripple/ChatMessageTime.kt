package com.plasticbuild.ripple

import android.content.Context
import android.text.format.DateFormat
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.util.Date
import java.util.UUID

/** Optional presentation metadata. Zero means the original message time is unknown. */
internal object ChatMessageTime {
    private const val LAST_SUPPORTED_MILLIS = 253402300799999L // End of year 9999.
    fun known(value: Long): Boolean = value in 1..LAST_SUPPORTED_MILLIS
    fun now(): Long = System.currentTimeMillis().takeIf(::known) ?: 0L
    fun write(writer: JsonWriter, value: Long) {
        if (known(value)) writer.name("createdAt").value(value)
    }
    fun read(reader: JsonReader): Long {
        if (reader.peek() != JsonToken.NUMBER) { reader.skipValue(); return 0L }
        return reader.nextString().toLongOrNull()?.takeIf(::known) ?: 0L
    }
    fun format(context: Context, value: Long): String? {
        if (!known(value)) return null
        val instant = Date(value)
        // Read the current locale, timezone and Android 12/24-hour preference at presentation time.
        return DateFormat.getDateFormat(context).format(instant) + " · " + DateFormat.getTimeFormat(context).format(instant)
    }
}

/** One reply identity survives deltas, debounced history snapshots, partial retention and completion. */
internal data class ChatMessageIdentity(val id: String = UUID.randomUUID().toString(),
    val createdAt: Long = ChatMessageTime.now()) {
    fun assistant(text: String, attachments: List<LumoAttachment> = emptyList(), tools: List<String> = emptyList(),
        replySource: ReplySource? = null): LumoMessage =
        LumoMessage("assistant", text, attachments, id = id, tools = tools, replySource = replySource, createdAt = createdAt)
}
