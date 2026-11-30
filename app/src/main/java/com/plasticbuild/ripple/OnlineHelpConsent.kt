package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

/** A normal consent refusal, distinct from coroutine or privacy-owner cancellation. */
internal class OnlineHelpNotApproved(helper: ChatProvider) :
    IOException("Online help was not approved. Nothing was sent to ${helper.title}.")

/** Runs before an online helper can inspect, summarize, or transmit this turn. */
internal object OnlineHelpConsent {
    suspend fun requireApproval(context: Context, helper: ChatProvider,
        authorize: (suspend (ChatProvider) -> Boolean)?) {
        if (ChatRoutingSettings.localOnly(context))
            throw IOException("Local only is on. Nothing was sent to an online helper.")
        if ((GhostOnlinePolicy.active() || AssistantHelpSettings.askBeforeOnline(context)) && authorize?.invoke(helper) != true)
            throw OnlineHelpNotApproved(helper)
        currentCoroutineContext().ensureActive()
        if (ChatRoutingSettings.localOnly(context))
            throw IOException("Local only is on. Nothing was sent to an online helper.")
    }
}
