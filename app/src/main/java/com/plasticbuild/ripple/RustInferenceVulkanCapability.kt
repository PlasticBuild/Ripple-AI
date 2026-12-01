package com.plasticbuild.ripple

import android.os.Bundle
import org.json.JSONObject

/** Availability only: neither a model compatibility decision nor a measured performance claim. */
internal enum class RustInferenceVulkanCapability(val wire: String) {
    AVAILABLE("available"), UNAVAILABLE("unavailable"), NOT_COMPILED("not_compiled");
    companion object {
        fun fromWire(wire: String) = entries.single { it.wire == wire }
    }
}

/** Closed no-content protocol. Capability lifetime includes the fresh process's proven death. */
internal object RustInferenceVulkanCapabilityProtocol {
    const val MAX_TOTAL_MS = 5_000L
    const val CLEANUP_RESERVE_MS = 1_000L
    const val MAX_NATIVE_MS = MAX_TOTAL_MS - CLEANUP_RESERVE_MS
    private val base = setOf("version", "epoch", "request", "code", "retired")

    fun remaining(deadlineMs: Long, nowMs: Long): Long = (deadlineMs - nowMs).also {
        require(it in 1..MAX_TOTAL_MS) { "Capability budget is exhausted" }
    }

    fun validateRequest(endpoint: RustInferenceWorkerEndpoint?, data: Bundle) {
        require(endpoint == RustInferenceWorkerEndpoint.VULKAN_CAPABILITY)
        require(data.keySet() == setOf("version", "epoch", "request", "timeoutMs"))
        require(data.get("version") is Int && data.getInt("version") == RustInferenceWorkerProtocol.VERSION)
        require(data.get("epoch") is Long && data.getLong("epoch") > 0)
        require(data.get("request") is Long && data.getLong("request") > 0)
        require(data.get("timeoutMs") is Long && data.getLong("timeoutMs") in 1..MAX_NATIVE_MS)
    }

    fun fromNative(json: JSONObject): RustInferenceVulkanCapability {
        require(json.keys().asSequence().toSet() == setOf("schema", "status", "runtimeRetired", "modelLoaded", "generationDispatched"))
        require(json.get("schema") is Int && json.getInt("schema") == 1)
        require(json.get("status") is String && json.get("runtimeRetired") == true &&
            json.get("modelLoaded") == false && json.get("generationDispatched") == false)
        return RustInferenceVulkanCapability.fromWire(json.getString("status"))
    }

    fun terminal(result: RustInferenceVulkanCapability) = Bundle().apply {
        putInt("capabilitySchema", 1)
        putString("capabilityStatus", result.wire)
        putBoolean("noModel", true)
        putBoolean("noGenerate", true)
    }

    fun fromTerminal(data: Bundle): RustInferenceVulkanCapability {
        require(data.keySet() == base + setOf("capabilitySchema", "capabilityStatus", "noModel", "noGenerate"))
        require(data.get("version") is Int && data.getInt("version") == RustInferenceWorkerProtocol.VERSION)
        require(data.get("epoch") is Long && data.getLong("epoch") > 0 &&
            data.get("request") is Long && data.getLong("request") > 0)
        require(data.get("code") is Int && data.getInt("code") == RustInferenceWorkerProtocol.OK && data.get("retired") == true)
        require(data.get("capabilitySchema") is Int && data.getInt("capabilitySchema") == 1 &&
            data.get("capabilityStatus") is String && data.get("noModel") == true && data.get("noGenerate") == true)
        return RustInferenceVulkanCapability.fromWire(requireNotNull(data.getString("capabilityStatus")))
    }
}
