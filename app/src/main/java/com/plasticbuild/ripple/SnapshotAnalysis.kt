package com.plasticbuild.ripple

import com.plasticbuild.ripple.data.Snapshot
import org.json.JSONArray
import org.json.JSONObject

/** Coordinates refer to the saved photo's original pixel dimensions, never a UI preview. */
data class SnapshotAnalysisBlock(
    val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int,
    val translatedText: String? = null, val sourceLanguage: String? = null,
)

/** Pending stages are retained after interruption; missing optional models never erase OCR. */
data class SnapshotAnalysis(
    val snapshotId: String, val capturedAt: Long, val width: Int, val height: Int,
    val completedAt: Long, val blocks: List<SnapshotAnalysisBlock> = emptyList(),
    val ocrStatus: String = "pending", val translationStatus: String = "pending",
    val descriptionStatus: String = "pending", val description: String? = null,
    val modelRevision: String? = null, val targetLanguage: String = "en",
    val notes: List<String> = emptyList(), val pipelineVersion: Int = 1, val availableModelsKey: String? = null,
) {
    val complete: Boolean get() = ocrStatus == "complete" && translationStatus == "complete" && descriptionStatus == "complete"
    fun matches(snapshot: Snapshot) = snapshotId == snapshot.id && capturedAt == snapshot.capturedAt &&
        width == snapshot.width && height == snapshot.height && pipelineVersion == 1

    internal fun json(): String {
        val value = JSONObject().put("version", 1).put("pipelineVersion", pipelineVersion)
            .put("snapshotId", snapshotId).put("capturedAt", capturedAt).put("width", width).put("height", height)
            .put("completedAt", completedAt).put("ocrStatus", ocrStatus).put("translationStatus", translationStatus)
            .put("descriptionStatus", descriptionStatus).put("description", description ?: JSONObject.NULL)
            .put("modelRevision", modelRevision ?: JSONObject.NULL).put("targetLanguage", targetLanguage)
            .put("availableModelsKey", availableModelsKey ?: JSONObject.NULL)
            .put("notes", JSONArray(notes)).put("blocks", JSONArray().apply { blocks.forEach { block ->
                put(JSONObject().put("text", block.text).put("left", block.left).put("top", block.top)
                    .put("right", block.right).put("bottom", block.bottom)
                    .put("translatedText", block.translatedText ?: JSONObject.NULL)
                    .put("sourceLanguage", block.sourceLanguage ?: JSONObject.NULL))
            } })
        return value.toString().also { require(it.toByteArray(Charsets.UTF_8).size <= 512 * 1024) }
    }

    companion object {
        internal fun parse(raw: String): SnapshotAnalysis {
            require(raw.toByteArray(Charsets.UTF_8).size <= 512 * 1024)
            val json = JSONObject(raw)
            require(json.getInt("version") == 1 && json.optInt("pipelineVersion", 1) == 1)
            val width = json.getInt("width"); val height = json.getInt("height")
            require(width in 1..32768 && height in 1..32768)
            fun nullable(obj: JSONObject, key: String) = if (obj.isNull(key)) null else obj.optString(key).takeIf { it.isNotBlank() }
            val values = json.getJSONArray("blocks")
            require(values.length() <= 400)
            val blocks = (0 until values.length()).map { index ->
                val block = values.getJSONObject(index)
                SnapshotAnalysisBlock(block.getString("text"), block.getInt("left"), block.getInt("top"), block.getInt("right"), block.getInt("bottom"),
                    nullable(block, "translatedText"), nullable(block, "sourceLanguage")).also {
                    require(it.text.length <= 16000 && (it.translatedText?.length ?: 0) <= 32000)
                    require(it.left in 0 until width && it.right in (it.left + 1)..width && it.top in 0 until height && it.bottom in (it.top + 1)..height)
                }
            }
            fun status(key: String) = json.getString(key).also { require(it in setOf("pending", "complete", "unavailable", "failed")) }
            val notes = json.optJSONArray("notes") ?: JSONArray()
            require(notes.length() <= 12)
            val description = nullable(json, "description").also { require((it?.length ?: 0) <= 16000) }
            return SnapshotAnalysis(json.getString("snapshotId"), json.getLong("capturedAt"), width, height,
                json.getLong("completedAt"), blocks, status("ocrStatus"), status("translationStatus"), status("descriptionStatus"),
                description, nullable(json, "modelRevision"), json.optString("targetLanguage", "en"),
                (0 until notes.length()).map { notes.getString(it).also { text -> require(text.length <= 300) } },
                availableModelsKey = nullable(json, "availableModelsKey"))
        }
    }
}

data class SnapshotAnalysisProgress(val snapshotId: String? = null, val stage: String = "", val error: String? = null, val running: Boolean = false)
