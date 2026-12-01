package com.plasticbuild.ripple

import android.graphics.Rect
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.floor

internal object LocusProtocol {
    const val VERSION = 1
    const val HELLO = 1; const val READY = 2; const val GROUND = 3
    const val CANCEL = 4; const val CLOSE = 5; const val PROGRESS = 6; const val RESULT = 7; const val ERROR = 8
    const val MAX_RGB_BYTES = 64 * 1024 * 1024
    const val MAX_EXPRESSION_BYTES = 512
    const val MAX_RESULT_BYTES = 16 * 1024
    const val TIMEOUT_MS = 180_000L
    const val JOIN_MS = 15_000L
    const val MIN_AVAILABLE_BYTES = 6L * 1024 * 1024 * 1024
    const val LOW_MEMORY_RESERVE_BYTES = 512L * 1024 * 1024
    const val MANIFEST_SHA = "aeab7adad5996af68f623c03ac1ff6c2c33870eb708767cdc6582a32e898eca2"
    const val FORMAT = "RippleLocusOriginalOverlay-v1"
    fun validateInput(width: Int, height: Int, bytes: Long, expression: String) {
        require(width in 1..32768 && height in 1..32768 && width.toLong() * height * 3 == bytes && bytes in 1..MAX_RGB_BYTES.toLong())
        require(expression.isNotBlank() && expression.toByteArray(Charsets.UTF_8).size in 1..MAX_EXPRESSION_BYTES && '\u0000' !in expression)
        require("<|" !in expression && "|>" !in expression) { "Describe the target without model control tokens." }
    }
}

internal data class LocusResult(val requestId: Long, val captureGeneration: Long, val captureSha256: String,
    val width: Int, val height: Int, val normalized: List<Float>, val pixels: List<Float>, val confidence: Float, val refinement: LocusRefinement? = null) {
    fun selection(): Rect = Rect(floor(pixels[0].toDouble()).toInt().coerceIn(0, width-1),
        floor(pixels[1].toDouble()).toInt().coerceIn(0, height-1), ceil(pixels[2].toDouble()).toInt().coerceIn(1, width),
        ceil(pixels[3].toDouble()).toInt().coerceIn(1, height))
    companion object {
        fun decode(raw: String, request: Long, generation: Long, sha: String, width: Int, height: Int,
                   execution: LocusExecutionExpectation = LocusExecutionExpectation.OriginalBf16): LocusResult {
            require(raw.toByteArray(Charsets.UTF_8).size in 1..LocusProtocol.MAX_RESULT_BYTES)
            val v=JSONObject(raw)
            require(width in 1..32768 && height in 1..32768 && v.getLong("requestId")==request && request>0 &&
                v.getLong("captureGeneration")==generation && generation>0 && v.getString("captureSha256")==sha &&
                sha.matches(Regex("[a-f0-9]{64}")) && v.getInt("width")==width && v.getInt("height")==height &&
                v.getInt("layoutVersion")==1 && v.getString("manifestSha256")==LocusProtocol.MANIFEST_SHA)
            fun four(name:String):List<Float> {val a=v.getJSONArray(name);require(a.length()==4);return (0..3).map{a.getDouble(it).toFloat().also{n->require(n.isFinite())}}}
            val box=four("xyxy");val pixels=four("capturePixels");val confidence=v.getDouble("confidence").toFloat()
            require(confidence.isFinite() && confidence in 0f..1f && box.all{it in 0f..1f} && box[0]<box[2] && box[1]<box[3])
            val dimensions=listOf(width,height,width,height)
            require(pixels.indices.all { kotlin.math.abs(pixels[it]-box[it]*dimensions[it])<=.02f })
            val refinement = if (v.has("refinement")) v.getJSONObject("refinement").let { meta ->
                require(meta.getString("policy") == "draft-context-edge-v1")
                LocusRefinement(meta.getInt("completedPasses"), meta.getString("status"))
            } else null
            execution.validate(v, refinement)
            return LocusResult(request,generation,sha,width,height,box,pixels,confidence,refinement)
        }
    }
}
