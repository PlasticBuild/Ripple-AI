package com.plasticbuild.ripple

/** A setting can revoke a live capture, but only its explicit tool selector can add access. */
internal class CaptureFeatureAccess(initial: Map<Pair<String, Boolean>, Boolean>) {
    private val admitted = initial.filterValues { it }.keys.toMutableSet()
    private val previous = initial.toMutableMap()

    /** Editing a saved connection cannot send an already captured screen to it. */
    fun revokeProvider(id: String, explicit: MutableSet<Pair<String, Boolean>>) {
        listOf(false, true).forEach { translation ->
            val key = id to translation
            admitted.remove(key)
            explicit.remove(key)
        }
    }

    fun allows(id: String, translation: Boolean, enabled: Boolean,
        explicit: MutableSet<Pair<String, Boolean>>): Boolean {
        val key = id to translation
        if (!enabled && previous[key] == true) {
            admitted.remove(key)
            explicit.remove(key)
        }
        previous[key] = enabled
        return key in admitted && enabled || key in explicit
    }
}
