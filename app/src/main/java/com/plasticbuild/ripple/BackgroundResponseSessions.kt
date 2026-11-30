package com.plasticbuild.ripple

/** Service generations cannot retire or cancel a lease belonging to a later start. */
internal class BackgroundResponseSessions<T> {
    private data class Entry<T>(val value: T, var session: Long?)
    private val entries = linkedMapOf<String, Entry<T>>()
    private var session: Long? = null
    private var sequence = 0L
    @Synchronized fun add(id: String, value: T): Boolean {
        entries[id] = Entry(value, session)
        return session != null
    }
    @Synchronized fun activate(): Pair<Long, List<T>> {
        val owner = session ?: (++sequence).also { session = it }
        entries.values.forEach { if (it.session == null) it.session = owner }
        return owner to entries.values.filter { it.session == owner }.map { it.value }
    }
    @Synchronized fun active(id: String) = session != null && entries[id]?.session == session
    @Synchronized fun value(id: String): T? = entries[id]?.value
    @Synchronized fun snapshot(): List<Pair<String, T>> = entries.map { it.key to it.value.value }
    /** Foreground work survives intentional service retirement; old destruction cannot own it. */
    @Synchronized fun detach() {
        entries.values.forEach { it.session = null }
        session = null
    }
    @Synchronized fun hasWork() = entries.isNotEmpty()
    @Synchronized fun remove(id: String) { entries.remove(id) }
    @Synchronized fun retireIfIdle(owner: Long): Boolean {
        if (entries.isNotEmpty() || session != null && session != owner) return false
        session = null
        return true
    }
    @Synchronized fun end(owner: Long): List<T> {
        val owned = entries.filterValues { it.session == owner }
        owned.keys.forEach(entries::remove)
        if (session == owner) session = null
        return owned.values.map { it.value }
    }
    @Synchronized fun clear(): List<T> = entries.values.map { it.value }.also { entries.clear(); session = null }
}
