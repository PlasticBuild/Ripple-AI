package com.plasticbuild.ripple

enum class SearchPreloadMode(val key: String, val title: String, val description: String) {
    LOCAL("local", "Local preparation",
        "More privacy. Prepare the selection on this device. An online agent receives it only when you open that agent and its sharing settings allow it. Local only still waits for Send."),
    DIRECT("direct", "Direct background upload",
        "Faster results when available. Send the selection directly to enabled supported agents while another tab is open. Local only, Ghost and photo-sharing choices still apply.");

    companion object {
        /** Missing/unknown old preferences never silently authorize new background sharing. */
        fun fromKey(value: String?): SearchPreloadMode = entries.firstOrNull { it.key == value } ?: LOCAL
    }
}
