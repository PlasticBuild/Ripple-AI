package com.plasticbuild.ripple.maps

import android.graphics.Color
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.core.graphics.ColorUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RippleMapStyleTest {
    private fun original() = RuntimeEnvironment.getApplication().assets.open("ripple-maps-liberty.json")
        .bufferedReader(Charsets.UTF_8).use { it.readText() }
    private fun palette(dark: Boolean) = RippleMapPalette.from(if (dark) darkColorScheme() else lightColorScheme(), dark)
    private fun layer(root: JSONObject, id: String): JSONObject = root.getJSONArray("layers").let { layers ->
        (0 until layers.length()).map(layers::getJSONObject).single { it.getString("id") == id }
    }
    private fun canonical(value: Any?): Any? = when (value) {
        JSONObject.NULL, null -> null
        is JSONObject -> value.keys().asSequence().toList().sorted().associateWith { canonical(value.get(it)) }
        is JSONArray -> (0 until value.length()).map { canonical(value.get(it)) }
        is Number -> value.toDouble() // JSON serialization may spell an unchanged 1.0 as 1.
        else -> value
    }

    @Test @Config(qualifiers = "night") fun contextPaletteUsesSystemNightMode() {
        val p = RippleMapPalette.from(RuntimeEnvironment.getApplication())
        assertTrue(p.dark)
        assertTrue(ColorUtils.calculateLuminance(p.land) < .2)
        assertTrue(ColorUtils.calculateContrast(p.ink, p.land) >= 4.5)
    }

    @Test fun paletteUsesMaterialRolesInsteadOfFixedMapHues() {
        val base = lightColorScheme()
        val p = RippleMapPalette.from(base, false)
        assertNotEquals(p.majorRoad, RippleMapPalette.from(base.copy(primary = ComposeColor.Red), false).majorRoad)
        assertNotEquals(p.water, RippleMapPalette.from(base.copy(secondary = ComposeColor.Green), false).water)
        assertNotEquals(p.vegetation, RippleMapPalette.from(base.copy(tertiary = ComposeColor.Blue), false).vegetation)
        assertNotEquals(p.land, RippleMapPalette.from(base.copy(surface = ComposeColor.White), false).land)
    }

    @Test fun textContrastRemainsReadableWithNeutralAndColoredPalettes() {
        for (surface in listOf(0xff000000, 0xffffffff, 0xff777777, 0xffddbbdd, 0xff182020)) {
            val scheme = lightColorScheme(surface = ComposeColor(surface), primary = ComposeColor.Gray,
                secondary = ComposeColor.Gray, tertiary = ComposeColor.Gray)
            for (dark in listOf(false, true)) {
                val p = RippleMapPalette.from(scheme, dark)
                assertTrue(ColorUtils.calculateContrast(p.ink, p.land) >= 4.5)
                assertNotEquals(p.land, p.road)
                assertNotEquals(p.water, p.vegetation)
                assertEquals(255, Color.alpha(p.land))
            }
        }
    }

    @Test fun transformPreservesSourcesGeometryWidthsFiltersLabelsAndOrder() {
        val source = original()
        for (dark in listOf(false, true)) {
            val before = JSONObject(source)
            val after = JSONObject(RippleMapStyle.transform(source, palette(dark)))
            val oldLayers = before.getJSONArray("layers")
            val newLayers = after.getJSONArray("layers")
            assertEquals(111, oldLayers.length())
            assertEquals(oldLayers.length(), newLayers.length())
            before.remove("layers"); after.remove("layers")
            assertEquals(canonical(before), canonical(after)) // Sources, URLs, attribution, glyphs and sprites.
            val paintColors = setOf("background-color", "fill-color", "fill-outline-color", "fill-extrusion-color", "line-color", "text-color", "text-halo-color")
            for (i in 0 until oldLayers.length()) {
                val old = oldLayers.getJSONObject(i)
                val fresh = newLayers.getJSONObject(i)
                val id = old.getString("id")
                assertEquals(id, fresh.getString("id"))
                for (entry in listOf(old, fresh)) {
                    val paint = entry.optJSONObject("paint")
                    paintColors.forEach { paint?.remove(it) }
                    if (id in setOf("landcover_wetland", "road_area_pattern")) paint?.remove("fill-pattern")
                    if (paint?.length() == 0) entry.remove("paint")
                    if (id == "natural_earth") {
                        val layout = entry.optJSONObject("layout")
                        layout?.remove("visibility")
                        if (layout?.length() == 0) entry.remove("layout")
                    }
                }
                assertEquals(id, canonical(old), canonical(fresh))
            }
        }
        assertEquals(source, original()) // Never rewrite the bundled asset.
    }

    @Test fun darkMapCoversAirportBuildingsWaterAndAllRoadFamilies() {
        val p = palette(true)
        val themed = JSONObject(RippleMapStyle.transform(original(), p))
        fun painted(id: String, property: String) = layer(themed, id).getJSONObject("paint").getString(property)
        assertEquals(RippleMapStyle.hex(p.land), painted("background", "background-color"))
        assertEquals(RippleMapStyle.hex(p.landuse), painted("aeroway_fill", "fill-color"))
        assertEquals(RippleMapStyle.hex(p.building), painted("building-3d", "fill-extrusion-color"))
        assertEquals(RippleMapStyle.hex(p.water), painted("waterway_tunnel", "line-color"))
        for (id in listOf("road_minor", "tunnel_minor", "bridge_street")) assertEquals(RippleMapStyle.hex(p.road), painted(id, "line-color"))
        for (id in listOf("road_motorway", "tunnel_motorway", "bridge_motorway")) assertEquals(RippleMapStyle.hex(p.majorRoad), painted(id, "line-color"))
        for (id in listOf("road_minor_casing", "tunnel_motorway_casing", "bridge_street_casing")) assertEquals(RippleMapStyle.hex(p.casing), painted(id, "line-color"))
    }

    @Test fun darkRasterAndPatternExceptionsAreReversibleWithoutChangingOpacity() {
        val source = JSONObject(original())
        val dark = JSONObject(RippleMapStyle.transform(original(), palette(true)))
        val light = JSONObject(RippleMapStyle.transform(original(), palette(false)))
        assertEquals("none", layer(dark, "natural_earth").getJSONObject("layout").getString("visibility"))
        assertEquals(canonical(layer(source, "natural_earth")), canonical(layer(light, "natural_earth")))
        for (id in listOf("landcover_wetland", "road_area_pattern")) {
            assertFalse(layer(dark, id).getJSONObject("paint").has("fill-pattern"))
            assertEquals(layer(source, id).getJSONObject("paint").getString("fill-pattern"), layer(light, id).getJSONObject("paint").getString("fill-pattern"))
        }
    }

    @Test fun shieldsStayContrastedAndIconOnlySymbolsStayUntouched() {
        val source = JSONObject(original())
        for (dark in listOf(false, true)) {
            val p = palette(dark)
            val themed = JSONObject(RippleMapStyle.transform(original(), p))
            assertEquals("#ffffff", layer(themed, "highway-shield-us-interstate").getJSONObject("paint").getString("text-color"))
            for (id in listOf("highway-shield-non-us", "road_shield_us")) assertEquals("#000000", layer(themed, id).getJSONObject("paint").getString("text-color"))
            for (id in listOf("label_city", "highway-name-minor", "water_name_line_label")) {
                val paint = layer(themed, id).getJSONObject("paint")
                assertEquals(RippleMapStyle.hex(p.ink), paint.getString("text-color"))
                assertEquals(RippleMapStyle.hex(p.land), paint.getString("text-halo-color"))
            }
            for (id in listOf("road_one_way_arrow", "road_one_way_arrow_opposite")) assertEquals(canonical(layer(source, id)), canonical(layer(themed, id)))
        }
    }

    @Test fun cacheReusesEqualPaletteAndBoundsOutputsToTwo() = runBlocking<Unit> {
        var reads = 0
        val source = original()
        val cache = RippleMapStyleCache { reads++; source }
        val firstPalette = palette(false)
        val secondPalette = palette(true)
        val first = cache.get(firstPalette)
        assertSame(first, cache.get(firstPalette.copy()))
        val second = cache.get(secondPalette)
        cache.get(firstPalette.copy(land = Color.RED))
        assertSame(second, cache.get(secondPalette))
        assertNotSame(first, cache.get(firstPalette))
        assertEquals(1, reads)
    }

    @Test fun cancellationDuringAssetReadStopsPreparationAndAllowsRetry() = runBlocking<Unit> {
        val source = original()
        val started = CountDownLatch(1)
        val finishRead = CountDownLatch(1)
        val cache = RippleMapStyleCache {
            started.countDown()
            check(finishRead.await(5, TimeUnit.SECONDS))
            source
        }
        val request = launch { cache.get(palette(true)); fail("Canceled request published a style") }
        try {
            assertTrue(withContext(Dispatchers.IO) { started.await(5, TimeUnit.SECONDS) })
            request.cancel()
        } finally { finishRead.countDown() }
        request.join()
        assertTrue(request.isCancelled)
        assertEquals(111, JSONObject(cache.get(palette(true))).getJSONArray("layers").length())
    }

    @Test fun longTransformChecksCancellationBetweenLayers() {
        var checks = 0
        assertThrows(CancellationException::class.java) {
            RippleMapStyle.transform(original(), palette(true)) { if (++checks == 3) throw CancellationException() }
        }
        assertEquals(3, checks)
    }

    @Test fun supersededOrDestroyedStyleCallbacksCannotPublish() {
        val gate = MapStyleRequestGate()
        val first = gate.next()
        val second = gate.next()
        assertFalse(gate.accepts(first))
        assertTrue(gate.accepts(second))
        gate.close()
        assertFalse(gate.accepts(first))
        assertFalse(gate.accepts(second))
        assertThrows(IllegalStateException::class.java) { gate.next() }
    }
}
