package com.plasticbuild.ripple

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.widget.Toast

/** Explicit standalone workspace; it never selects a conversation or sends an attachment. */
internal object OfflinePdfWorkspace {
    const val PROCESS_SUFFIX = ":pdf"
    const val EXTRA_LEASE = "offline_pdf_lease"
    const val EXTRA_ROUTE = "offline_pdf_route"
    const val EXTRA_OCR_ENGINE = "offline_pdf_ocr_engine"

    fun launch(context: Context) {
        if (!CoreTestFeatures.documents) return
        if (!DocumentToolPack.installed(context) && !DocumentToolPack.bundled(context)) {
            Toast.makeText(context, DocumentToolPack.INSTALL_MESSAGE, Toast.LENGTH_LONG).show()
            return
        }
        var current = context
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Context, Boolean>())
        while (current !is Activity && current is ContextWrapper && seen.add(current)) current = current.baseContext
        val host = current as? Activity ?: return
        var lease: String? = null
        try {
            lease = ExternalActivityGuard.begin(host, host.packageName)
            host.startActivity(Intent(host, OfflinePdfActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_LEASE, lease)
                .putExtra(EXTRA_OCR_ENGINE, PdfOcrSettings.selected(host).id))
        } catch (_: Exception) {
            ExternalActivityGuard.finish(host, lease)
            Toast.makeText(host, "PDF tools could not open. Your chat is unchanged.", Toast.LENGTH_LONG).show()
        }
    }

}
