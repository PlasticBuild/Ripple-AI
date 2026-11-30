package com.plasticbuild.ripple

/** Blocks aliasing an ordinary profile while its asynchronous cookie clear is unresolved. */
internal class BrowserCookieClearGate {
    data class Attempt internal constructor(val id: Long, val names: Set<String>)
    private var next = 0L
    private var active: Attempt? = null
    private val blocked = mutableSetOf<String>()
    private val pending = mutableSetOf<String>()

    @Synchronized fun begin(names: Collection<String>): Attempt? {
        if (active != null) return null
        val attempt = Attempt(++next, names.toSet())
        active = attempt
        blocked.addAll(attempt.names)
        pending.clear(); pending.addAll(attempt.names)
        return attempt
    }
    @Synchronized fun restore(names: Collection<String>) { blocked.addAll(names) }
    @Synchronized fun reconcileExisting(names: Set<String>) { if (active == null) blocked.retainAll(names) }
    @Synchronized fun owns(attempt: Attempt, name: String): Boolean = active == attempt && name in pending
    @Synchronized fun blocked(name: String): Boolean = name in blocked
    @Synchronized fun completed(attempt: Attempt, name: String): Boolean {
        if (active != attempt || !pending.remove(name)) return false
        blocked.remove(name)
        return true
    }
    @Synchronized fun failed(attempt: Attempt, name: String) {
        if (active == attempt) pending.remove(name) // Preserve the barrier until an explicit retry.
    }
    @Synchronized fun finish(attempt: Attempt): Boolean {
        if (active != attempt) return false
        active = null; pending.clear()
        return attempt.names.none { it in blocked }
    }
    @Synchronized fun timedOut(attempt: Attempt) {
        if (active == attempt) { active = null; pending.clear() }
    }
}
