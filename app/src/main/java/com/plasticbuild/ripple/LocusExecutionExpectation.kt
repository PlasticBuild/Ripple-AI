package com.plasticbuild.ripple

import org.json.JSONObject

/** Expected execution comes from the selected, verified installation, never from result JSON. */
internal sealed class LocusExecutionExpectation {
    abstract fun validate(result: JSONObject, refinement: LocusRefinement?)
    protected fun integer(value: JSONObject, name: String): Long = when (val number = value.get(name)) {
        is Int -> number.toLong()
        is Long -> number
        else -> throw IllegalArgumentException("LOCUS execution count must be an integer")
    }

    data object OriginalBf16 : LocusExecutionExpectation() {
        override fun validate(result: JSONObject, refinement: LocusRefinement?) {
            require(integer(result, "schema") == 1L && result.getString("format") == LocusProtocol.FORMAT &&
                result.getString("dtype") == "bf16" && !result.has("execution") && !result.has("precision") && !result.has("preparationInstallation"))
        }
    }

    /** The caller retains the matching compiled and original file leases until native teardown. */
    class QnnHtp(admittedCompiledManifestHashes: Set<String>,private val preparation:LocusPreparationExpectation?=null) : LocusExecutionExpectation() {
        private val admitted = admittedCompiledManifestHashes.toSet()
        init {
            require(admitted.isNotEmpty() && admitted.size <= 64 && admitted.all {
                it.matches(Regex("[a-f0-9]{64}")) && it.any { digit -> digit != '0' }
            })
        }
        override fun validate(result: JSONObject, refinement: LocusRefinement?) {
            require(integer(result, "schema") == 2L && result.getString("format") == "RippleLocusNpu-v1" &&
                !result.has("dtype"))
            val passes = requireNotNull(refinement).completedPasses
            require(integer(result.getJSONObject("refinement"), "completedPasses") == passes.toLong())
            val execution = result.getJSONObject("execution")
            require(execution.getString("backend") == "qnn_htp" && execution.getString("ort") == "1.29.0" &&
                execution.getString("qnn") == "2.7.0" && execution.getString("qairt") == "2.51.0")
            val manifests = execution.getJSONArray("compiledManifestSha256s")
            require(manifests.length() == passes && (0 until passes).all { manifests.getString(it) in admitted })
            val stages = 59L * passes
            require(integer(execution, "neuralStages") == stages &&
                integer(execution, "htpExecutions") in stages..8192L && integer(execution, "cpuFallbackStages") == 0L)
            val precision = result.getJSONObject("precision")
            require(precision.getString("preparation") == "bf16_source_to_f32" &&
                precision.getString("transport") == "f16_f32" &&
                precision.getString("compute") == "qnn_htp_fp16_mixed_rms_bounded128_mul" &&
                precision.getString("softmax") == "f32_graph_boundary")
            preparation?.validate(result)
        }
    }
}
