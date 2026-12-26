package com.plasticbuild.ripple.utils

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import com.plasticbuild.ripple.SmartHit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.plasticbuild.ripple.ExternalActivityGuard

/** Only explicit QR and SmartScan actions may open another app. Decoding does nothing externally. */
internal object QrActions {
    internal fun createIntent(value: String): Intent? {
        if (value.isBlank() || value.any { it.isISOControl() }) return null
        val uri = Uri.parse(value.trim()).normalizeScheme()
        val action = when (uri.scheme) {
            "http", "https" -> {
                if (uri.host.isNullOrBlank()) return null
                Intent.ACTION_VIEW
            }
            "tel" -> Intent.ACTION_DIAL
            "sms" -> Intent.ACTION_SENDTO
            "geo" -> Intent.ACTION_VIEW
            else -> return null
        }
        if (uri.scheme !in setOf("http", "https") &&
            (!uri.isOpaque || uri.schemeSpecificPart.isNullOrBlank())) return null
        return Intent(action, uri)
    }

    fun open(context: Context, value: String): Boolean {
        return launch(context, createIntent(value) ?: return false)
    }

    // SMART OCR hits have their own typed actions. Keep QR URL permissions unchanged.
    fun openSmartHit(context: Context, hit: SmartHit): Boolean {
        if (hit.uri.any { it.isISOControl() }) return false
        val uri = Uri.parse(hit.uri).normalizeScheme()
        val intent = when (uri.scheme) {
            "mailto" -> if (uri.isOpaque && !uri.schemeSpecificPart.isNullOrBlank())
                Intent(Intent.ACTION_SENDTO, uri) else return false
            "upi" -> if (uri.host == "pay" && !uri.getQueryParameter("pa").isNullOrBlank())
                Intent(Intent.ACTION_VIEW, uri) else return false
            "tel", "https", "http" -> createIntent(hit.uri) ?: return false
            else -> return false
        }
        return intent.action == hit.action && launch(context, intent)
    }

    fun openContact(context: Context, result: QrResult.VCard): Boolean =
        launch(context, Intent(Intent.ACTION_INSERT).apply {
            type = ContactsContract.RawContacts.CONTENT_TYPE
            result.name?.let { putExtra(ContactsContract.Intents.Insert.NAME, it) }
            result.phone?.let { putExtra(ContactsContract.Intents.Insert.PHONE, it) }
            result.email?.let { putExtra(ContactsContract.Intents.Insert.EMAIL, it) }
        })

    private fun launch(context: Context, request: Intent): Boolean {
        val host = activity(context)
        if (host != null && (host.isFinishing || host.isDestroyed ||
                host is LifecycleOwner && !host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))) return false
        // Keep Activity-originated handoffs in the host task, just like document pickers.
        // The existing guard removes the activation touch overlay until the host returns.
        if (host == null) request.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return handoff(request,
            enter = { host?.let { ExternalActivityGuard.begin(it) } },
            leave = { ExternalActivityGuard.finish(context, it) },
            start = context::startActivity)
    }

    /** Test seam: inspect the real intent without starting external apps or mutating contacts. */
    internal fun handoff(request: Intent, enter: () -> String?, leave: (String) -> Unit,
                         start: (Intent) -> Unit): Boolean {
        var token: String? = null
        return try {
            token = enter()
            start(request)
            // Success means the target UI opened, not that a call/message/action completed.
            true
        } catch (_: Exception) {
            token?.let(leave)
            false
        }
    }

    private fun activity(context: Context): Activity? {
        var current = context
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Context, Boolean>())
        while (visited.add(current)) {
            if (current is Activity) return current
            current = (current as? ContextWrapper)?.baseContext ?: return null
        }
        return null
    }
}
