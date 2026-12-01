package com.plasticbuild.ripple

/** A choice applies to one destination, capture and unchanged media policy, never a passive grant. */
internal class ScreenPhotoConsent {
    private data class Key(val engine: String, val capture: Int, val policy: Long)
    private val choices = mutableMapOf<Key, OnlineMediaMode>()
    fun choose(engine: String, capture: Int, policy: Long, choice: OnlineMediaMode) {
        choices[Key(engine, capture, policy)] = choice
    }
    fun resolve(engine: String, capture: Int, policy: Long, saved: OnlineMediaMode, ask: Boolean): OnlineMediaMode? =
        if (ask) choices[Key(engine, capture, policy)] else saved
    fun clear() = choices.clear()
}
