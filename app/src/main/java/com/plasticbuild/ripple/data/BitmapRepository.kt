/*
 *
 *  * Copyright (C) 2025 AKS-Labs (original author)
 *  *
 *  * This program is free software: you can redistribute it and/or modify
 *  * it under the terms of the GNU General Public License as published by
 *  * the Free Software Foundation, either version 3 of the License, or
 *  * (at your option) any later version.
 *  *
 *  * This program is distributed in the hope that it will be useful,
 *  * but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  * GNU General Public License for more details.
 *  *
 *  * You should have received a copy of the GNU General Public License
 *  * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 */

package com.plasticbuild.ripple.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import com.plasticbuild.ripple.CaptureSaveRegion
import com.plasticbuild.ripple.GhostPreferences
import com.plasticbuild.ripple.ScreenImageSavePreferences
import kotlinx.coroutines.Job

object BitmapRepository {
    private var screenshot: Bitmap? = null
    private var captureStartedAt = 0L
    private var snapshotContext: Context? = null
    private var privateCapture = false
    private var ghost: Boolean? = null
    private var passivePreparationSuppressed = false
    private var captureSelection: CaptureSaveRegion? = null
    private var automaticActionAccepted = false
    private var copyTextOnly = false
    private var acceptedCopyTextGeneration = 0L
    private var captureEpoch = 0L
    /** Reject deferred text actions even when a new capture reuses the same bitmap. */
    val textOwnerRevision: Long get() = captureEpoch

    fun setScreenshot(bitmap: Bitmap?, context: Context? = null) {
        // Reusing this exact frozen owner is not a new capture or new permission.
        if (bitmap != null && bitmap === screenshot) return
        captureEpoch++
        screenshot = bitmap
        captureSelection = null
        automaticActionAccepted = false
        copyTextOnly = false
        acceptedCopyTextGeneration = 0L
        passivePreparationSuppressed = false
        captureStartedAt = if (bitmap == null) 0L else SystemClock.uptimeMillis()
        snapshotContext = context?.applicationContext ?: context
        ghost = context?.let(GhostPreferences::keepOn)
        privateCapture = ghost == true
        // Privacy is chosen in the capture UI. Defer normal snapshot storage
        // until that owner closes; a later Ghost choice must not follow a save.
    }

    fun getScreenshot(): Bitmap? {
        return screenshot
    }

    /** Persist only the selected geometry; downstream chats may own or recycle their crop bitmap. */
    internal fun selectCaptureRegion(bitmap: Bitmap?, region: CaptureSaveRegion): Boolean {
        if (bitmap == null || bitmap !== screenshot || bitmap.isRecycled) return false
        require(region.right <= bitmap.width && region.bottom <= bitmap.height)
        captureSelection = region
        automaticActionAccepted = true
        copyTextOnly = false
        return true
    }

    /** Translate qualifies the original, without widening an already accepted circle. */
    internal fun acceptTranslation(bitmap: Bitmap?): Boolean {
        if (bitmap == null || bitmap !== screenshot || bitmap.isRecycled) return false
        if (captureSelection == null) captureSelection = fullRegion(bitmap)
        automaticActionAccepted = true
        copyTextOnly = false
        return true
    }

    /** Opening the Copy Text tool is opt-in; passive OCR never calls this method. */
    internal fun acceptCopyText(bitmap: Bitmap?): Boolean {
        if (bitmap == null || bitmap !== screenshot || bitmap.isRecycled) return false
        val owner = snapshotContext ?: return false
        if (!ScreenImageSavePreferences.copyTextAutomatic(owner)) return false
        if (!automaticActionAccepted) {
            captureSelection = fullRegion(bitmap)
            automaticActionAccepted = true
            copyTextOnly = true
            acceptedCopyTextGeneration = ScreenImageSavePreferences.copyTextGeneration.get()
        }
        // Copy Text cannot widen or revoke an already accepted circle/Fullscreen/Translate.
        return true
    }

    private fun fullRegion(bitmap: Bitmap): CaptureSaveRegion =
        CaptureSaveRegion.from(Rect(0, 0, bitmap.width, bitmap.height), bitmap.width, bitmap.height)

    /** Preparation/admission may fail or replace its owner; only an accepted selection changes save bounds. */
    internal fun selectCaptureRegionAfterAcceptance(bitmap: Bitmap?, region: CaptureSaveRegion,
        prepareAndAccept: () -> Boolean): Boolean {
        val epoch = captureEpoch
        if (!prepareAndAccept()) return false
        // Some assistant screens are not repository owners. Their normal selection action still
        // succeeds, while this identity check prevents a stale callback from changing a replacement.
        if (captureEpoch == epoch) selectCaptureRegion(bitmap, region)
        return true
    }

    internal fun captureRegion(bitmap: Bitmap?): CaptureSaveRegion? =
        captureSelection.takeIf { bitmap != null && bitmap === screenshot }

    fun getCaptureStartedAt(bitmap: Bitmap?): Long = if (bitmap === screenshot) captureStartedAt else 0L
    fun captureGhost(bitmap: Bitmap?): Boolean? = if (bitmap != null && bitmap === screenshot) ghost else null
    fun captureIsPublic(bitmap: Bitmap?): Boolean = bitmap != null && bitmap === screenshot && !privateCapture
    fun passivePreparationSuppressed(bitmap: Bitmap?): Boolean =
        bitmap != null && bitmap === screenshot && passivePreparationSuppressed

    /** New chat does not authorize more processing of the previous frozen screen. */
    fun suppressPassivePreparation(bitmap: Bitmap?): Boolean {
        if (bitmap == null || bitmap !== screenshot) return false
        passivePreparationSuppressed = true
        return true
    }

    fun setGhost(bitmap: Bitmap?, enabled: Boolean) {
        if (bitmap == null || bitmap !== screenshot) return
        ghost = enabled
        if (enabled) makePrivate(bitmap)
    }

    fun makePrivate(bitmap: Bitmap?) {
        if (bitmap != null && bitmap === screenshot) { privateCapture = true; snapshotContext = null }
    }

    /** An explicit Save owns this capture's persistence, even if its UI closes during encoding. */
    fun suppressAutomaticSave(bitmap: Bitmap?) {
        if (bitmap != null && bitmap === screenshot) snapshotContext = null
    }

    fun finishCapture(bitmap: Bitmap?): Job? {
        if (bitmap == null || bitmap !== screenshot) return null
        val owner = snapshotContext
        snapshotContext = null
        val region = captureSelection
        val copyOnly = copyTextOnly
        val copyGeneration = acceptedCopyTextGeneration
        val stillEligible = {
            owner != null && !GhostPreferences.keepOn(owner) &&
                (!copyOnly || ScreenImageSavePreferences.copyTextAutomatic(owner) &&
                    ScreenImageSavePreferences.copyTextGeneration.get() == copyGeneration)
        }
        return if (!privateCapture && owner != null && automaticActionAccepted && region != null &&
            !bitmap.isRecycled && stillEligible())
            SnapshotStore.recordCapture(owner, bitmap, region, stillEligible) else null
    }

    fun clear() {
        captureEpoch++
        screenshot = null
        captureSelection = null
        automaticActionAccepted = false
        copyTextOnly = false
        acceptedCopyTextGeneration = 0L
        captureStartedAt = 0L
        snapshotContext = null
        privateCapture = false
        ghost = null
        passivePreparationSuppressed = false
    }
}
