/* Ripple / Maps integration. GPL-3.0-or-later. */
package com.plasticbuild.ripple.maps

import android.content.Intent
import android.net.Uri
import java.util.Locale

/** Coordinates and user-selected text only. This contract never contains executable actions. */
internal data class MapPlace(
    val latitude: Double? = null,
    val longitude: Double? = null,
    val label: String = "",
    val query: String = "",
) {
    init {
        require((latitude == null) == (longitude == null))
        require(latitude == null || (latitude.isFinite() && latitude in -90.0..90.0))
        require(longitude == null || (longitude.isFinite() && longitude in -180.0..180.0))
        require(label.length <= 240 && label.none(Char::isISOControl))
        require(query.length <= 500 && query.none(Char::isISOControl))
        require(latitude != null || query.isNotBlank())
    }
    val hasCoordinates get() = latitude != null
    val title get() = label.ifBlank { query.ifBlank { "Selected place" } }
    fun geoUri(): Uri {
        val point = latitude?.let { "$it,$longitude" }
        val search = point?.let { it + label.takeIf(String::isNotBlank)?.let { value -> "($value)" }.orEmpty() } ?: query
        return Uri.parse("geo:${point ?: "0,0"}?q=${Uri.encode(search)}")
    }
    /** Readable chat reference; map handoffs and saved pins retain their full precision. */
    fun referenceText(displayTitle: String = title): String {
        val reference = if (!hasCoordinates) geoUri() else {
            val point = String.format(Locale.ROOT, "%.6f,%.6f", latitude, longitude)
            val search = point + label.takeIf(String::isNotBlank)?.let { "($it)" }.orEmpty()
            Uri.parse("geo:$point?q=${Uri.encode(search)}")
        }
        return displayTitle + "\n" + reference
    }
}

/** v1 shared with Maps. Unknown protocol versions and malformed coordinates fail closed. */
internal object MapsPlaceContract {
    const val VERSION = 1
    const val MAPS_PACKAGE = "app.vela"
    const val PICK_PLACE = "app.vela.action.PICK_PLACE"
    const val OPEN_PLACE = "app.vela.action.OPEN_PLACE"
    const val RIPPLE_OPEN_PLACE = "com.plasticbuild.ripple.action.OPEN_PLACE"
    const val PROTOCOL = "app.vela.extra.PROTOCOL_VERSION"
    const val LATITUDE = "app.vela.extra.LATITUDE"
    const val LONGITUDE = "app.vela.extra.LONGITUDE"
    const val LABEL = "app.vela.extra.LABEL"
    const val QUERY = "app.vela.extra.QUERY"
    const val MODE = "app.vela.extra.MODE"
    const val BROWSE = "browse"
    const val NAVIGATE = "navigate"

    fun write(intent: Intent, place: MapPlace?, mode: String = BROWSE): Intent {
        require(mode == BROWSE || mode == NAVIGATE)
        intent.putExtra(PROTOCOL, VERSION).putExtra(MODE, mode)
        place?.let {
            if (it.hasCoordinates) intent.putExtra(LATITUDE, it.latitude!!).putExtra(LONGITUDE, it.longitude!!)
            intent.putExtra(LABEL, it.label).putExtra(QUERY, it.query)
        }
        return intent
    }

    fun read(intent: Intent?): MapPlace? = runCatching {
        intent ?: return null
        if (intent.getIntExtra(PROTOCOL, -1) != VERSION) return null
        if (intent.hasExtra(MODE) && intent.getStringExtra(MODE) !in setOf(BROWSE, NAVIGATE)) return null
        val latitude = if (intent.hasExtra(LATITUDE)) intent.getDoubleExtra(LATITUDE, Double.NaN) else null
        val longitude = if (intent.hasExtra(LONGITUDE)) intent.getDoubleExtra(LONGITUDE, Double.NaN) else null
        MapPlace(latitude, longitude, intent.getStringExtra(LABEL).orEmpty(), intent.getStringExtra(QUERY).orEmpty())
    }.getOrNull()

    fun fromSharedText(raw: String?): MapPlace? {
        if (raw == null || raw.length !in 1..2048 || raw.any { it.isISOControl() && it !in "\r\n\t" }) return null
        val text = raw.trim()
        val geo = Regex("(?i)geo:[^\\s]+").find(text)?.value
        if (geo != null) {
            val parsed = parseGeo(geo) ?: return null
            val heading = text.substringBefore(geo).trim().replace(Regex("\\s+"), " ")
            return parsed.copy(label = parsed.label.ifBlank { heading.take(240) })
        }
        // Other shares are displayed as a bounded query. A URL is never opened automatically.
        val query = text.replace(Regex("\\s+"), " ")
        if (query.length !in 1..500) return null
        return runCatching { MapPlace(query = query) }.getOrNull()
    }

    fun parseGeo(raw: String): MapPlace? = runCatching {
        if (raw.length > 2048) return null
        val uri = Uri.parse(raw)
        if (!uri.scheme.equals("geo", true)) return null
        // geo URIs are opaque; getQueryParameter is not valid for them.
        val body = uri.encodedSchemeSpecificPart
        val q = body.substringAfter('?', "").split('&').firstOrNull { it.substringBefore('=') == "q" }
            ?.substringAfter('=')?.let(Uri::decode)
        val coordinates = Regex("^([+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)),([+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+))(?:\\((.*)\\))?$")
        val payload = q ?: body.substringBefore('?').substringBefore(';')
        val match = coordinates.matchEntire(payload)
        if (match != null) MapPlace(match.groupValues[1].toDouble(), match.groupValues[2].toDouble(), match.groupValues[3])
        else if (q != null && q.isNotBlank()) MapPlace(query = q) else null
    }.getOrNull()
}
