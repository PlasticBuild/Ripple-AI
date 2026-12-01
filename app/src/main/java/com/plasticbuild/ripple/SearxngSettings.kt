package com.plasticbuild.ripple

import android.content.Context
import java.net.URI
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Explicit instance configuration. Legacy source switches are never read as permission. */
internal object SearxngSettings {
    const val ENDPOINT_KEY = "searxng66_endpoint"
    const val REVISION_KEY = "searxng66_revision"
    const val ENABLED_KEY = "searxng66_enabled"
    const val TEXT_KEY = "searxng66_text_verified"
    const val IMAGES_KEY = "searxng66_images_verified"
    val keys = setOf(ENDPOINT_KEY, REVISION_KEY, ENABLED_KEY, TEXT_KEY, IMAGES_KEY)
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    data class Snapshot(val endpoint: String = "", val revision: String = "", val enabled: Boolean = false,
        val textVerified: Boolean = false, val imagesVerified: Boolean = false)
    private val lock = Any()
    private fun prefs(context: Context) = context.getSharedPreferences("circle_custom", 0)

    /** No DNS or request is performed while editing; transport separately pins checked public DNS. */
    fun canonicalEndpoint(value: String): String? {
        val raw = value.trim().trimEnd('/')
        if (raw.isEmpty() || raw.length > 1600) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (uri.rawQuery != null || uri.rawFragment != null || uri.rawUserInfo != null ||
            PublicWebReader.safeUrl(raw) == null) return null
        val path = uri.rawPath.orEmpty()
        if ("//" in path || path.split('/').any { it == "." || it == ".." } ||
            Regex("%(?:2e|2f|5c|25)", RegexOption.IGNORE_CASE).containsMatchIn(path)) return null
        val host = uri.host.lowercase(Locale.ROOT)
        return "https://$host$path"
    }

    fun snapshot(context: Context): Snapshot = synchronized(lock) {
        val p = prefs(context)
        val endpoint = runCatching { p.getString(ENDPOINT_KEY, "").orEmpty() }.getOrDefault("")
        val revision = runCatching { p.getString(REVISION_KEY, "").orEmpty() }.getOrDefault("")
        val valid = endpoint.isNotEmpty() && canonicalEndpoint(endpoint) == endpoint &&
            runCatching { UUID.fromString(revision).toString() == revision }.getOrDefault(false)
        if (!valid) Snapshot() else {
            val text = runCatching { p.getBoolean(TEXT_KEY, false) }.getOrDefault(false)
            Snapshot(endpoint, revision, text && runCatching { p.getBoolean(ENABLED_KEY, false) }.getOrDefault(false),
                text, runCatching { p.getBoolean(IMAGES_KEY, false) }.getOrDefault(false))
        }
    }
    fun current(context: Context, expected: Snapshot) = snapshot(context) == expected
    fun configured(context: Context) = snapshot(context).endpoint.isNotEmpty()
    fun enabled(context: Context) = snapshot(context).enabled
    fun textReady(context: Context) = snapshot(context).let { it.enabled && it.textVerified }
    fun imagesReady(context: Context) = snapshot(context).let { it.enabled && it.textVerified && it.imagesVerified }
    // An opaque revision invalidates grants/caches without placing a private endpoint in them.
    fun fingerprint(context: Context) = snapshot(context).let { "${it.revision}:${it.enabled}:${it.textVerified}:${it.imagesVerified}" }

    fun save(context: Context, endpoint: String): Snapshot = synchronized(lock) {
        val canonical = if (endpoint.isBlank()) "" else requireNotNull(canonicalEndpoint(endpoint)) {
            "Use a public HTTPS server on port 443, without login details, query or fragment."
        }
        prefs(context).edit().putString(ENDPOINT_KEY, canonical).putString(REVISION_KEY, UUID.randomUUID().toString())
            .putBoolean(ENABLED_KEY, false).putBoolean(TEXT_KEY, false).putBoolean(IMAGES_KEY, false).apply()
        changes.value++
        snapshot(context)
    }
    /** Test completion is accepted only by the exact configuration that started it; never enables. */
    fun recordVerification(context: Context, expected: Snapshot, text: Boolean, images: Boolean): Boolean = synchronized(lock) {
        if (expected.endpoint.isEmpty() || !current(context, expected) || ChatRoutingSettings.localOnly(context)) return@synchronized false
        prefs(context).edit().putString(REVISION_KEY, UUID.randomUUID().toString())
            .putBoolean(ENABLED_KEY, false).putBoolean(TEXT_KEY, text).putBoolean(IMAGES_KEY, images).apply()
        changes.value++
        true
    }
    fun setEnabled(context: Context, enabled: Boolean): Boolean = synchronized(lock) {
        val before = snapshot(context)
        if (enabled && (before.endpoint.isEmpty() || !before.textVerified)) return@synchronized false
        if (before.enabled != enabled) {
            prefs(context).edit().putBoolean(ENABLED_KEY, enabled).putString(REVISION_KEY, UUID.randomUUID().toString()).apply()
            changes.value++
        }
        true
    }
}
