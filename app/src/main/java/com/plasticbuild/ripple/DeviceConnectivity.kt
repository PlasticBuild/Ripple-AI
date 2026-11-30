package com.plasticbuild.ripple

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import java.io.IOException

internal data class ConnectivitySnapshot(val airplane: Boolean?, val internet: Boolean?, val wifi: Boolean?, val validated: Boolean?) {
    fun promptStatus(): String {
        val network = when { internet == false -> "offline"; validated == true -> "Android-validated";
            internet == true -> "internet-capable, unverified"; else -> "unknown" }
        return "Device: airplane=${airplane ?: "unknown"}, active Wi-Fi=${wifi ?: "unknown"}, network=$network. Local AI works offline; online tools need connection and approval."
    }
    fun description(): String = buildString {
        append("Airplane mode ").append(when (airplane) { true -> "on"; false -> "off"; else -> "unknown" })
        append("; Wi-Fi ").append(when (wifi) { true -> "connected"; false -> "not the active network"; else -> "unknown" })
        append("; internet ").append(when { internet == false -> "unavailable"; validated == true -> "validated by Android"; else -> "unverified" })
        append(". Installed Local AI, OCR, object detection and offline speech can work without internet. Online AI, live search, place lookup and weather need internet and their existing approval. Do not claim to have used unavailable tools; offer local reasoning or a later retry.")
    }
}

/** Read Android state at request time; never probe a server, toggle radios or infer Wi-Fi from airplane mode. */
internal object DeviceConnectivity {
    fun read(context: Context): ConnectivitySnapshot {
        val airplane = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0 }.getOrNull()
        return runCatching {
            val manager = context.getSystemService(ConnectivityManager::class.java)
                ?: return@runCatching ConnectivitySnapshot(airplane, null, null, null)
            val active = manager.activeNetwork
            val caps = active?.let(manager::getNetworkCapabilities)
            ConnectivitySnapshot(airplane, caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: false,
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ?: false,
                caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: false)
        }.getOrDefault(ConnectivitySnapshot(airplane, null, null, null))
    }

    fun requireOnline(context: Context, tool: String) {
        val state = read(context)
        if (state.internet == false) throw IOException("$tool needs an internet connection. " +
            (if (state.airplane == true) "Airplane mode is on; you can enable Wi-Fi or try again later. " else "Reconnect or try again later. ") +
            "Installed Local AI still works offline. Nothing was sent.")
    }
}
