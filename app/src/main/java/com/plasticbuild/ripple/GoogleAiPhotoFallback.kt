package com.plasticbuild.ripple

/** Query-only Google Images owner. No Android, transport, website or mutable UI reads. */
internal class GoogleAiPhotoFallback {
    data class Key(val revision: Long, val request: Long, val document: Double, val response: Long,
        val messageId: String, val answer: String)
    data class Work internal constructor(val generation: Long, val key: Key, val query: String, val contextual: Boolean)

    private var generation = 0L
    private var request: Long? = null
    private var query: String? = null
    private var resolveFromReply = false
    private var visualContext: String? = null
    private var observed: Key? = null
    private var settled = false
    private var attempted = false
    private var current: Work? = null

    /** Captured named query or explicit contextual resolution at the verified Send acknowledgement. */
    @Synchronized fun sent(request: Long, query: String?, resolveFromReply: Boolean = false, visualContext: String? = null) {
        cancel()
        if (request <= 0) return
        this.request = request
        this.query = query?.takeIf { it.length in 2..240 && it.none(Char::isISOControl) }
        this.resolveFromReply = resolveFromReply
        this.visualContext = visualContext?.takeIf { resolveFromReply && GoogleAiPhotoSubject.safe(it) == it }
        attempted = false
    }

    /** Two equal settled observations; one stable Work identity and one attempt per Send. */
    @Synchronized fun observe(key: Key, complete: Boolean, hasPageImages: Boolean, eligible: Boolean): Work? {
        // A delayed older observation cannot revoke a newer request's work.
        if (key.request != request || query == null && !resolveFromReply) return null
        if (hasPageImages) { cancel(); return null }
        val resolvedQuery = subject(key.answer)
        if (!eligible || !complete || !key.document.isFinite() || key.document <= 0 ||
            key.response <= 0 || key.messageId.isBlank() || key.answer.isBlank() || resolvedQuery == null) {
            revokeCurrent(); observed = null; settled = false
            return null
        }
        if (observed != key) {
            revokeCurrent(); observed = key; settled = false
            return null
        }
        settled = true
        current?.let { return it }
        if (attempted) return null
        attempted = true
        return Work(generation, key, resolvedQuery, resolveFromReply).also { current = it }
    }

    private fun subject(answer: String): String? = query ?: if (resolveFromReply) {
        GoogleAiPhotoIntent.queryFromReply(answer) ?: GoogleAiPhotoSubject.fromCurrentReply(answer) ?:
            visualContext?.takeIf { GoogleAiPhotoSubject.mayUsePreviousDescription(answer) }
    } else null

    @Synchronized fun hasSubject(answer: String): Boolean = subject(answer) != null

    private fun revokeCurrent() {
        if (current != null) { generation++; current = null }
    }

    @Synchronized fun owns(work: Work): Boolean = current === work && settled &&
        work.generation == generation && work.key.request == request &&
        (work.query == query || query == null && resolveFromReply) && observed == work.key

    /** Stop/reset/hide/switch/privacy loss; a new verified Send is required to re-enable. */
    @Synchronized fun cancel() {
        generation++; request = null; query = null; observed = null
        resolveFromReply = false; visualContext = null
        settled = false; attempted = true; current = null
    }
}
