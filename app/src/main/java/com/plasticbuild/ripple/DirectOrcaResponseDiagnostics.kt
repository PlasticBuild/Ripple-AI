package com.plasticbuild.ripple

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import org.json.JSONObject

/** Closed metadata only: no reply string, path, exception message or arbitrary native code is retained. */
internal object DirectOrcaResponseDiagnostics {
    enum class ReceiverStage { READY_FIELDS, READY_PID, READY_PROCESS, READY_OWN_PROCESS,
        RESULT_STATE, RESULT_FIELDS, RESULT_CODE, RESULT_NATIVE }
    enum class ServiceStage(val wire: Int) {
        CONVERT_FIELDS(1), DESCRIPTORS(2), NATIVE_LOAD(3), NATIVE_CONVERT(4), NATIVE_RESULT(5), FD_RETIRE(6);
        companion object { fun from(wire: Any?): ServiceStage? = if (wire is Int) entries.firstOrNull { it.wire == wire } else null }
    }
    enum class NativeFailure(val value: String?) {
        NONE(null), INVALID_REQUEST("invalid_request"), BUSY("converter_busy"), CANCELLED("converter_cancelled"),
        DEADLINE("converter_deadline"), IO("converter_io"), FORMAT("invalid_gguf"), UNSUPPORTED("unsupported_gguf"),
        RANGE("gguf_bounds"), SOURCE_CHANGED("source_changed"), OUTPUT_NOT_EMPTY("output_not_empty"),
        READBACK("target_readback"), RESTART("converter_restart_required"), MEMORY("converter_memory"),
        FAILED("converter_failed"), UNKNOWN(null), MALFORMED(null)
    }
    enum class CauseKind { IO, STATE, ARGUMENT, JSON, OTHER }
    class BoundedCause internal constructor(val stage: ReceiverStage, val serviceStage: ServiceStage?,
        val code: Int?, val nativeFailure: NativeFailure, val kind: CauseKind, failure: Exception) :
        Exception("Preparation check: receiver=$stage service=${serviceStage?.name ?: "NONE"} code=${code ?: -1} native=$nativeFailure cause=$kind") {
        init { stackTrace = failure.stackTrace.take(24).toTypedArray() }
    }
    fun rejected(stage: ReceiverStage, serviceStage: ServiceStage?, code: Int?, nativeFailure: NativeFailure,
        failure: Exception): IOException {
        val kind=when(failure) { is IOException->CauseKind.IO; is IllegalStateException->CauseKind.STATE
            is IllegalArgumentException->CauseKind.ARGUMENT; is org.json.JSONException->CauseKind.JSON; else->CauseKind.OTHER }
        return IOException("Model preparation response was rejected", BoundedCause(stage,serviceStage,
            code?.takeIf { it in DirectOrcaProtocol.OK..DirectOrcaProtocol.DEADLINE },nativeFailure,kind,failure))
    }
    fun nativeFailure(bytes: ByteArray): NativeFailure = try {
        require(bytes.size in 1..DirectOrcaProtocol.MAX_RESULT)
        val text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        val raw=JSONObject(text).get("failureCode")
        if (raw === JSONObject.NULL) NativeFailure.NONE
        else if (raw is String) NativeFailure.entries.firstOrNull { it.value != null && it.value == raw } ?: NativeFailure.UNKNOWN
        else NativeFailure.UNKNOWN
    } catch (_: Exception) { NativeFailure.MALFORMED }
}
