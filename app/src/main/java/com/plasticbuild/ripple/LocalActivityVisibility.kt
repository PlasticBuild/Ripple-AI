package com.plasticbuild.ripple

/** Identity matters: registration may begin after an Activity's onStart callback. */
internal class LocalActivityVisibility {
    private val started = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
    fun start(host: Any) { started.add(host) }
    fun only(host: Any): Boolean = started.size == 1 && started.contains(host)
    fun stop(host: Any, changingConfiguration: Boolean): Boolean {
        started.remove(host)
        return started.isEmpty() && !changingConfiguration
    }
}
