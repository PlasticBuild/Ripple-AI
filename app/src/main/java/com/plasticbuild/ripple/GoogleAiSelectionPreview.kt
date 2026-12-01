package com.plasticbuild.ripple

import android.graphics.Bitmap
import java.lang.ref.WeakReference

/** Local presentation only: never an attachment, upload, message, history entry or bitmap owner. */
internal class GoogleAiSelectionPreview private constructor(
    owner: GoogleAiSearchState,
    private val ownerRevision: Long,
    private val browserSession: String,
    val captureRevision: Int,
    image: Bitmap,
) {
    private val owner = WeakReference(owner)
    private val image = WeakReference(image)

    /** A stale chat/browser handle cannot display another selection or keep its bitmap alive. */
    fun imageFor(currentOwner: GoogleAiSearchState, currentBrowserSession: String?): Bitmap? {
        if (owner.get() !== currentOwner || ownerRevision != currentOwner.revision || browserSession != currentBrowserSession)
            return null
        return image.get()?.takeUnless { it.isRecycled }
    }

    companion object {
        fun capture(owner: GoogleAiSearchState, browserSession: String?, captureRevision: Int,
            image: Bitmap?): GoogleAiSelectionPreview? {
            if (image == null || image.isRecycled || browserSession.isNullOrBlank()) return null
            return GoogleAiSelectionPreview(owner, owner.revision, browserSession, captureRevision, image)
        }
    }
}
