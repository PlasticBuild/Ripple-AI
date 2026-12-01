package com.plasticbuild.ripple

import org.json.JSONArray
import org.json.JSONObject

/** Stored as an ordinary text attachment; viewing it never performs a network request. */
internal object OnlineEvidenceCard {
    const val ATTACHMENT_NAME = "Ripple research sources"
    const val PREFIX = "ripple-evidence-v1:"
    const val MAX_METADATA = 65_536
    private val fields = setOf("id", "source", "title", "requestedUrl", "url", "kind", "excerpt")
    fun isCard(attachment: LumoAttachment) = attachment.name == ATTACHMENT_NAME && attachment.text?.startsWith(PREFIX) == true
    fun create(records: List<OnlineEvidenceRecord>): LumoAttachment? {
        if (!OnlineEvidence.validate(records)) return null
        val rows = JSONArray()
        records.forEach { row -> rows.put(JSONObject().put("id", row.id).put("source", row.source.name)
            .put("title", row.title).put("requestedUrl", row.requestedUrl).put("url", row.url)
            .put("kind", row.kind.name).put("excerpt", row.excerpt)) }
        val data = PREFIX + JSONObject().put("version", 1).put("records", rows)
        return data.takeIf { it.length <= MAX_METADATA }?.let { LumoAttachment(ATTACHMENT_NAME, text = it) }
    }
    fun read(attachment: LumoAttachment): List<OnlineEvidenceRecord>? = runCatching {
        if (!isCard(attachment) || attachment.images.isNotEmpty() || attachment.pdf != null || attachment.document != null) return null
        val data = attachment.text ?: return null
        if (data.length > MAX_METADATA) return null
        val root = JSONObject(data.removePrefix(PREFIX))
        if (root.keys().asSequence().toSet() != setOf("version", "records") || root.get("version") !is Int || root.getInt("version") != 1) return null
        val rows = root.getJSONArray("records")
        if (rows.length() !in 1..OnlineEvidence.MAX_RECORDS) return null
        val records = (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            if (row.keys().asSequence().toSet() != fields || fields.any { row.get(it) !is String }) return null
            OnlineEvidenceRecord(row.getString("id"), OnlineSource.valueOf(row.getString("source")), row.getString("title"),
                row.getString("requestedUrl"), row.getString("url"), OnlineEvidenceKind.valueOf(row.getString("kind")), row.getString("excerpt"))
        }
        records.takeIf(OnlineEvidence::validate)
    }.getOrNull()
}
