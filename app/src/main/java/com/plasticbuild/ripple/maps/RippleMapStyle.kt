/* Ripple / Maps integration. GPL-3.0-or-later. */
package com.plasticbuild.ripple.maps

import android.content.Context
import android.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

/** Transforms only visual paint roles; no geometry, labels, sources or network changes. */
internal object RippleMapStyle {
    private var cache: RippleMapStyleCache? = null

    suspend fun load(context: Context, palette: RippleMapPalette): String {
        val app = context.applicationContext
        val current = synchronized(this) {
            cache ?: RippleMapStyleCache {
                app.assets.open("ripple-maps-liberty.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.also { cache = it }
        }
        return current.get(palette)
    }

    internal fun transform(source: String, p: RippleMapPalette, checkActive: () -> Unit = {}): String {
        val root = JSONObject(source)
        val layers = root.getJSONArray("layers")
        for (i in 0 until layers.length()) {
            checkActive()
            val layer = layers.getJSONObject(i)
            val id = layer.getString("id")
            val type = layer.getString("type")
            val paint = layer.optJSONObject("paint") ?: JSONObject()
            fun color(key: String, value: Int) { paint.put(key, hex(value)) }
            when (type) {
                "background" -> color("background-color", p.land)
                "raster" -> if (p.dark && id == "natural_earth") {
                    val layout = layer.optJSONObject("layout") ?: JSONObject().also { layer.put("layout", it) }
                    layout.put("visibility", "none") // A baked daylight raster cannot adopt a vector palette.
                }
                "fill" -> {
                    val fill = when {
                        id == "water" -> p.water
                        id == "park" || id in vegetation -> p.vegetation
                        id == "building" -> p.building
                        id == "road_area_pattern" -> p.road
                        else -> p.landuse
                    }
                    color("fill-color", fill)
                    if (paint.has("fill-outline-color")) color("fill-outline-color", p.outline)
                    if (p.dark && id in setOf("landcover_wetland", "road_area_pattern")) paint.remove("fill-pattern")
                }
                "fill-extrusion" -> color("fill-extrusion-color", p.building)
                "line" -> color("line-color", when {
                    id.startsWith("waterway") -> p.water
                    id == "park_outline" -> p.vegetation
                    id.startsWith("boundary") || id.contains("rail") -> p.outline
                    id.endsWith("_casing") -> p.casing
                    id.contains("motorway") || id.contains("trunk_primary") -> p.majorRoad
                    else -> p.road
                })
                "symbol" -> if (layer.optJSONObject("layout")?.has("text-field") == true) {
                    // Shield sprites have their own background independent of the map theme.
                    // Preserve widths/fonts and use light ink only on the dark interstate shield.
                    if (id in shields) color("text-color", if (id == "highway-shield-us-interstate") Color.WHITE else Color.BLACK)
                    else {
                        color("text-color", p.ink)
                        color("text-halo-color", p.land)
                    }
                }
            }
            if (paint.length() > 0) layer.put("paint", paint)
        }
        checkActive()
        return root.toString()
    }

    internal fun hex(color: Int): String = String.format(Locale.ROOT, "#%06x", color and 0xffffff)
    private val vegetation = setOf("landcover_wood", "landcover_grass", "landcover_wetland", "landuse_pitch", "landuse_track", "landuse_cemetery")
    private val shields = setOf("highway-shield-non-us", "highway-shield-us-interstate", "road_shield_us")
}

/** One asset plus two small immutable outputs; all reading/parsing occurs off the UI thread. */
internal class RippleMapStyleCache(private val readSource: () -> String) {
    private val mutex = Mutex()
    private var source: String? = null
    private val outputs = LinkedHashMap<RippleMapPalette, String>(2, .75f, true)

    suspend fun get(palette: RippleMapPalette): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            val job = currentCoroutineContext()
            job.ensureActive()
            outputs[palette]?.let { return@withLock it }
            val original = source ?: readSource().also { source = it }
            job.ensureActive()
            val rendered = RippleMapStyle.transform(original, palette) { job.ensureActive() }
            job.ensureActive()
            outputs[palette] = rendered
            while (outputs.size > 2) outputs.remove(outputs.keys.first())
            rendered
        }
    }
}

/** Main-thread ticket used by both coroutine preparation and delayed native style callbacks. */
internal class MapStyleRequestGate {
    private var generation = 0L
    private var closed = false
    fun next(): Long { check(!closed); return ++generation }
    fun accepts(ticket: Long): Boolean = !closed && ticket == generation
    fun close() { closed = true; generation++ }
}
