package com.plasticbuild.ripple

import androidx.lifecycle.Lifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.LifecycleEventObserver

/** Only a resumed mounted host can take ownership. A paused replacement waits
 * for its own resume; outgoing callbacks cannot change its replacement's state.
 */
internal class BraveWebsiteHostLifecycle(private val broker: BraveWebsiteBroker,
    private val owner: Any?, private val lifecycle: Lifecycle) : AutoCloseable {
    private val token = Any()
    private var attached = false
    internal val mountToken: Any get() = token
    internal val foreground: Boolean get() = current && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    internal var resumeEpoch by mutableIntStateOf(0); private set
    // Read the observable token even before attach, so the effect's initial
    // registration invalidates a composition that initially rendered nothing.
    val current: Boolean get() = broker.hostMountCurrent(owner, token) && attached
    val requestForRendering: BraveWebsiteBroker.Request? get() = if (current) broker.pending else null
    private fun resumed() {
        if (attached && broker.registerHostMount(owner, token)) {
            broker.hostReturned(broker.pending); broker.ensureOwnedReferencePage(); resumeEpoch++
        }
    }
    private val listener = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_RESUME) resumed()
        else if (current) when (event) {
            Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                broker.hostLeftForeground()
                broker.pending?.let { request ->
                    if (request.ownedReferencePage != null) {
                        if (request.ownedReferencePage?.retain() != true) broker.hostPaused(request)
                    } else if (!broker.continueInBackground(request)) broker.hostPaused(request)
                }
            }
            Lifecycle.Event.ON_DESTROY -> {
                broker.hostLeftForeground()
                broker.pending?.let(::retainOrPause)
            }
            else -> Unit
        }
    }
    fun attach() {
        if (attached) return
        attached = true
        if (!broker.hostedBy(owner)) return
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) resumed()
        else if (!broker.hasHostMount(owner)) broker.hostLeftForeground()
        lifecycle.addObserver(listener)
    }
    fun requestDisposed(request: BraveWebsiteBroker.Request) {
        if (current) retainOrPause(request)
    }
    private fun retainOrPause(request: BraveWebsiteBroker.Request) {
        val retained = request.ownedReferencePage?.retain() ?: request.ownedTextPage?.retain() ?: false
        if (!retained) broker.hostPaused(request)
    }
    fun pageDisposed(request: BraveWebsiteBroker.Request) {
        if (current) broker.cancel(request)
    }
    override fun close() {
        lifecycle.removeObserver(listener)
        if (current) {
            broker.hostLeftForeground()
            broker.pending?.let(::retainOrPause)
            broker.unregisterHostMount(owner, token)
        }
        attached = false
    }
}
