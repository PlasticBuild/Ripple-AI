package com.plasticbuild.ripple

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Runs only in the main app process. The PDF process never writes the shared lease file. */
class OfflinePdfGuardReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val token = intent.getStringExtra(TOKEN)?.takeIf { it.length <= 80 } ?: return
        when (intent.action) {
            RETARGET -> if (ExternalActivityGuard.retarget(context, token, intent.getStringExtra(TARGET))) resultCode = Activity.RESULT_OK
            RELEASE -> { ExternalActivityGuard.finish(context, token); resultCode = Activity.RESULT_OK }
        }
    }
    companion object {
        const val RETARGET = "com.plasticbuild.ripple.offline_pdf.RETARGET"
        const val RELEASE = "com.plasticbuild.ripple.offline_pdf.RELEASE"
        const val TOKEN = "token"
        const val TARGET = "target"
    }
}
