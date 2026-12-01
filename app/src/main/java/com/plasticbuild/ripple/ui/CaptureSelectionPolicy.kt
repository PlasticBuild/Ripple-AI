package com.plasticbuild.ripple.ui

/** Browsing results must never draw a new capture on the frozen screen behind them. */
internal object CaptureSelectionPolicy {
    fun canSelect(resultsHidden: Boolean, sheetAnimating: Boolean, sharing: Boolean, menuOpen: Boolean,
        changingOwner: Boolean, copyMode: Boolean, smartMode: Boolean, qrMode: Boolean): Boolean =
        resultsHidden && !sheetAnimating && !sharing && !menuOpen && !changingOwner && !copyMode && !smartMode && !qrMode

    /** Ordinary/main capture keeps its original two gates. Assistant Find is an explicit owned selection. */
    fun canFindOnScreen(hasImage: Boolean, resultsHidden: Boolean, assistantUrl: String?, attachmentTarget: String?,
        recipientUrl: String?, hasCropCallback: Boolean, submissionEnabled: Boolean, resumed: Boolean,
        imageAlive: Boolean, recipientBusy: Boolean, settledSelection: Boolean): Boolean {
        if (!hasImage || !resultsHidden) return false
        if (assistantUrl == null) return true
        return assistantUrl.isNotBlank() && attachmentTarget == assistantUrl && recipientUrl == assistantUrl &&
            hasCropCallback && submissionEnabled && resumed && imageAlive && !recipientBusy && settledSelection
    }
}
