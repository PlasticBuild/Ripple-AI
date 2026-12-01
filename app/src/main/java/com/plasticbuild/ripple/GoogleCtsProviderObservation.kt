package com.plasticbuild.ripple

/** One actual CTS dispatch, never a passive page impression or the broker's inner observer.
 * The pending object and response generation are ownership evidence, not user content. */
internal class GoogleCtsProviderObservation {
    private data class Attempt(val owner: Any, val epoch: Long, val ticket: Long, var response: Long? = null)
    private var current: Attempt? = null

    fun begin(owner: Any, epoch: Long, visible: Boolean, hostOnly: Boolean, preloadAllowed: Boolean = false) {
        if ((!visible && !preloadAllowed) || hostOnly) return
        val prior = current
        if (prior != null && prior.owner === owner && prior.epoch == epoch) return
        prior?.let { ProviderHealth.cancel("google_ai", it.ticket) }
        current = Attempt(owner, epoch, ProviderHealth.begin("google_ai"))
    }

    fun sent(owner: Any, epoch: Long, response: Long) {
        current?.takeIf { it.owner === owner && it.epoch == epoch }?.response = response
    }

    fun complete(epoch: Long, response: Long) {
        val attempt = current?.takeIf { it.epoch == epoch && it.response == response } ?: return
        current = null
        ProviderHealth.succeed("google_ai", attempt.ticket)
    }

    fun fail(epoch: Long, failure: Throwable, owner: Any? = null) {
        val attempt = current?.takeIf { it.epoch == epoch && (owner == null || it.owner === owner) } ?: return
        current = null
        ProviderHealth.fail("google_ai", attempt.ticket, failure)
    }

    fun cancel(epoch: Long) {
        val attempt = current?.takeIf { it.epoch == epoch } ?: return
        current = null
        ProviderHealth.cancel("google_ai", attempt.ticket)
    }
}
