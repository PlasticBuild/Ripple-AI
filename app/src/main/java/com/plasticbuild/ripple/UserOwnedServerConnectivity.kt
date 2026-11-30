package com.plasticbuild.ripple

import android.content.Context

/** This exception removes only a public-internet precheck, never a routing/privacy/TLS gate. */
internal object UserOwnedServerConnectivity {
    fun requireReachableNetwork(context: Context, kind: ProviderKind, title: String) {
        if (kind != ProviderKind.LM_STUDIO) DeviceConnectivity.requireOnline(context, title)
        // A user-owned HTTPS endpoint may work over LAN/VPN without Android's
        // INTERNET capability. The bounded real socket/TLS request decides
        // reachability; no DNS/IP probe, radio change or alternate recipient.
    }
}
