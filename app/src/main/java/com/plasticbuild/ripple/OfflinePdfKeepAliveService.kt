package com.plasticbuild.ripple

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import java.util.UUID

/**
 * Browser-bound priority only; there is no Binder interface, document access or started service.
 * Chromium forwards only this component, dropping Intent extras. The active-workspace gate is
 * process-local lifetime control, not authentication of a caller UID or an external nonce.
 */
class OfflinePdfKeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = if (OfflinePdfKeepAlive.hasActiveWorkspace()) Binder() else null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopSelf(startId)
        return START_NOT_STICKY
    }

    companion object {
        // Chromium's documented reverse binding keeps the client process important while visible.
        const val EXTRA = "android.support.customtabs.extra.KEEP_ALIVE"
    }
}

/** Process-local capabilities expire at close or process death; nothing is written or logged. */
internal object OfflinePdfKeepAlive {
    private val owners = linkedMapOf<String, String>()
    @Synchronized fun begin(provider: String): String = UUID.randomUUID().toString().also { owners[it] = provider }
    @Synchronized fun active(token: String?, provider: String?): Boolean =
        token != null && token.length == 36 && provider != null && owners[token] == provider
    @Synchronized fun hasActiveWorkspace(): Boolean = owners.isNotEmpty()
    @Synchronized fun end(token: String?) { owners.remove(token) }
}
