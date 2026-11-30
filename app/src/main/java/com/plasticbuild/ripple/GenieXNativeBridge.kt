package com.plasticbuild.ripple

import androidx.annotation.Keep

/** Worker-only synchronous bridge. The caller owns verified files, the pack lease and retirement. */
@Keep
internal object GenieXNativeBridge {
    init {
        check(android.app.Application.getProcessName() == BuildConfig.APPLICATION_ID + ":inference")
        System.loadLibrary("ripple_geniex")
    }

    external fun initialize(packDirectory: String): Array<String>
    external fun load(requestId: Long, model: String, context: Int,
        threads: Int, batchThreads: Int, batch: Int, microBatch: Int): Long
    external fun generate(session: Long, requestId: Long,
        roles: Array<String>, contents: Array<String>, thinking: Boolean,
        maxTokens: Int, temperature: Float, topP: Float, topK: Int,
        minP: Float, repetitionPenalty: Float, seed: Int,
        callback: TokenCallback): Array<String>
    external fun cancel(session: Long, requestId: Long): Boolean
    external fun close(session: Long): Boolean

    @Keep
    fun interface TokenCallback { @Keep fun onToken(delta: String): Boolean }
}
