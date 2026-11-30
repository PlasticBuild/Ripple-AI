package com.plasticbuild.ripple

import androidx.annotation.Keep

/** Synchronous closed-value JNI only; no model, provider, tool or permission authority. */
@Keep
internal object RustCoreNative {
    const val EXPECTED_ABI = 1
    val available: Boolean = try {
        System.loadLibrary("ripple_core")
        abiVersion() == EXPECTED_ABI
    } catch (_: LinkageError) {
        false
    } catch (_: SecurityException) {
        false
    }

    external fun abiVersion(): Int
    external fun planV1(mode: Int, role: Int, scopeFlags: Int, decisionCode: Int, availabilityFlags: Int): Int
    external fun acceptable(text: String): Int
    external fun deterministic(text: String, hasHistory: Boolean): Int
    external fun decode(text: String): Int
}

/** Injected per coroutine test; shipping calls always use RustTaskRoutingPolicy. */
internal interface TaskRoutingPolicy {
    fun acceptable(question: String): Boolean
    fun deterministic(question: String, hasHistory: Boolean): AutomaticTaskDecision?
    fun decode(reply: String): AutomaticTaskDecision?
}

internal object RustTaskRoutingPolicy : TaskRoutingPolicy {
    // The mapping translates the closed ABI; it does not parse or classify text.
    private fun decision(code: Int): AutomaticTaskDecision? = when (code) {
        in 1..5 -> AutomaticTaskDecision(AutomaticTaskTier.SIMPLE, AutomaticAppContext.entries[code - 1])
        in 6..10 -> AutomaticTaskDecision(AutomaticTaskTier.COMPLEX, AutomaticAppContext.entries[code - 6])
        else -> null
    }

    private inline fun nativeOrNone(call: () -> Int): Int {
        if (!RustCoreNative.available) return 0
        return try { call() } catch (_: LinkageError) { 0 }
    }

    override fun acceptable(question: String): Boolean = nativeOrNone { RustCoreNative.acceptable(question) } == 1
    override fun deterministic(question: String, hasHistory: Boolean): AutomaticTaskDecision? =
        decision(nativeOrNone { RustCoreNative.deterministic(question, hasHistory) })
    override fun decode(reply: String): AutomaticTaskDecision? = decision(nativeOrNone { RustCoreNative.decode(reply) })
}
