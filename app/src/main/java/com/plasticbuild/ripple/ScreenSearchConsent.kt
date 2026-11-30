package com.plasticbuild.ripple

/** Per-capture consent. Preparing a URL/crop or selecting a tab never grants an upload. */
internal class ScreenSearchConsent {
    private val approvals = mutableSetOf<Pair<String, Int>>()
    fun approve(engine: String, imageRevision: Int) { approvals += engine to imageRevision }
    fun permits(localOnly: Boolean, engine: String, imageRevision: Int): Boolean =
        !localOnly || (engine to imageRevision) in approvals
    fun clear() = approvals.clear()
}
