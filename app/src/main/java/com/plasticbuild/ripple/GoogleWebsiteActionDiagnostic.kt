package com.plasticbuild.ripple

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** Fixed diagnostic vocabulary only: no website text, URL, question or exception message. */
internal data class GoogleWebsiteActionDiagnostic(
    val stage: Stage,
    val reason: Reason,
    val exception: ExceptionKind? = null,
) {
    enum class Stage(val label: String) { FILL("Fill"), SEND("Send") }
    enum class Reason(val label: String) {
        ORIGIN("page origin changed"), PAGE_ATTENTION("page requires verification"),
        DOCUMENT("document changed before the action"), AI_MODE("AI Mode was not active"),
        COMPOSER_COUNT("missing or duplicate composer"), COMPOSER_DISABLED("composer disabled"),
        COMPOSER_VALUE("composer text did not match"), FILL_VALUE("entered text did not match"),
        SEND_COUNT("missing or duplicate Send button"), SEND_DISABLED("Send button disabled"),
        SEND_MISSING("Send button has not appeared"), SEND_AMBIGUOUS("multiple Send buttons"),
        ACTION_REFUSED("page action refused"), MALFORMED_ACK("invalid acknowledgement"),
        WRONG_DOCUMENT("acknowledgement document mismatch"), WRONG_PHASE("acknowledgement phase mismatch"),
        CALLBACK_EXCEPTION("callback exception"), EVALUATION_EXCEPTION("evaluation exception")
    }
    enum class ExceptionKind(val label: String) {
        JSON("JSONException"), ARGUMENT("IllegalArgumentException"), STATE("IllegalStateException"),
        SECURITY("SecurityException"), UNSUPPORTED("UnsupportedOperationException"), OTHER("other exception")
    }
    val detail: String get() = stage.label + ": " + reason.label + (exception?.let { " [${it.label}]" } ?: "")

    companion object {
        fun native(stage: Stage, failure: Exception): GoogleWebsiteActionDiagnostic {
            val callback = failure is GoogleWebsiteCallbackException
            val cause = if (callback) failure.cause ?: failure else failure
            val kind = when (cause.javaClass) {
                JSONException::class.java -> ExceptionKind.JSON
                IllegalArgumentException::class.java -> ExceptionKind.ARGUMENT
                IllegalStateException::class.java -> ExceptionKind.STATE
                SecurityException::class.java -> ExceptionKind.SECURITY
                UnsupportedOperationException::class.java -> ExceptionKind.UNSUPPORTED
                else -> ExceptionKind.OTHER
            }
            return GoogleWebsiteActionDiagnostic(stage, if (callback) Reason.CALLBACK_EXCEPTION else Reason.EVALUATION_EXCEPTION, kind)
        }
    }
}

/** Wraps an asynchronous callback failure without putting its message in the UI. */
internal class GoogleWebsiteCallbackException(cause: Exception) : Exception("Google action callback failed", cause)

internal object GoogleWebsiteActionReceipt {
    private val common = setOf("ORIGIN", "PAGE_ATTENTION", "DOCUMENT", "AI_MODE", "COMPOSER_COUNT", "COMPOSER_VALUE")
    private val fill = common + setOf("COMPOSER_DISABLED", "FILL_VALUE")
    private val send = common + setOf("SEND_COUNT", "SEND_DISABLED", "SEND_MISSING", "SEND_AMBIGUOUS")
    private val waiting = setOf("SEND_MISSING", "SEND_DISABLED")
    data class Decoded(val state: String, val reason: GoogleWebsiteActionDiagnostic.Reason?)
    data class Observed(val state: String?, val diagnostic: GoogleWebsiteActionDiagnostic?)
    private class Invalid(val reason: GoogleWebsiteActionDiagnostic.Reason) : IllegalArgumentException()

    private fun decode(raw: String, document: Double): Decoded {
        require(raw.length <= 96_000)
        val outer = JSONTokener(raw)
        val first = outer.nextValue()
        require(outer.nextClean() == '\u0000')
        val row = when (val value = first) {
            is JSONObject -> value
            is String -> {
                val inner = JSONTokener(value)
                val decoded = inner.nextValue() as? JSONObject ?: error("Invalid action acknowledgement")
                require(inner.nextClean() == '\u0000')
                decoded
            }
            else -> error("Invalid action acknowledgement")
        }
        val keys = row.keys().asSequence().toSet()
        require(keys == setOf("state", "document") || keys == setOf("state", "document", "reason"))
        val actual = (row.get("document") as? Number)?.toDouble() ?: error("Invalid action document")
        require(actual.isFinite() && actual > 0 && document.isFinite() && document > 0)
        if (actual != document) throw Invalid(GoogleWebsiteActionDiagnostic.Reason.WRONG_DOCUMENT)
        val state = row.get("state") as? String ?: error("Invalid action state")
        require(state in setOf("filled", "sent", "failed", "waiting"))
        val reason = if (row.has("reason")) {
            val name = row.get("reason") as? String ?: error("Invalid action reason")
            require((state == "failed" && name in fill + send) || (state == "waiting" && name in waiting))
            GoogleWebsiteActionDiagnostic.Reason.valueOf(name)
        } else null
        require(state != "waiting" || reason != null)
        return Decoded(state, reason)
    }

    /** Compatibility entry point for the original strict parser tests/callers. */
    fun action(raw: String, document: Double): String = decode(raw, document).state

    fun observe(raw: String, document: Double, stage: GoogleWebsiteActionDiagnostic.Stage): Observed {
        val decoded = try { decode(raw, document) }
        catch (failure: Exception) {
            val reason = (failure as? Invalid)?.reason ?: GoogleWebsiteActionDiagnostic.Reason.MALFORMED_ACK
            return Observed(null, GoogleWebsiteActionDiagnostic(stage, reason))
        }
        val expected = if (stage == GoogleWebsiteActionDiagnostic.Stage.SEND) "sent" else "filled"
        if (decoded.state == "waiting" && stage == GoogleWebsiteActionDiagnostic.Stage.SEND)
            return Observed("waiting", GoogleWebsiteActionDiagnostic(stage, requireNotNull(decoded.reason)))
        if (decoded.state != "failed" && decoded.state != expected)
            return Observed(null, GoogleWebsiteActionDiagnostic(stage, GoogleWebsiteActionDiagnostic.Reason.WRONG_PHASE))
        if (decoded.reason != null && decoded.reason.name !in (if (stage == GoogleWebsiteActionDiagnostic.Stage.FILL) fill else send))
            return Observed(null, GoogleWebsiteActionDiagnostic(stage, GoogleWebsiteActionDiagnostic.Reason.MALFORMED_ACK))
        return Observed(decoded.state, if (decoded.state == "failed") GoogleWebsiteActionDiagnostic(stage,
            decoded.reason ?: GoogleWebsiteActionDiagnostic.Reason.ACTION_REFUSED) else null)
    }
}
