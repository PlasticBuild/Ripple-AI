package com.plasticbuild.ripple

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** The active reply owns this output; no global cache can attach sources to a later chat. */
internal data class OnlineEvidenceReply(val text: String, val attachment: LumoAttachment)

internal class OnlineEvidenceOutput(val publish: (OnlineEvidenceReply) -> Unit) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OnlineEvidenceOutput>
}
