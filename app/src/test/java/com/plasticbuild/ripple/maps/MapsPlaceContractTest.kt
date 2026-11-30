package com.plasticbuild.ripple.maps

import android.content.Intent
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import org.json.JSONObject
import org.robolectric.RuntimeEnvironment
import com.plasticbuild.ripple.LumoSupport
import com.plasticbuild.ripple.ExternalActivityGuard
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MapsPlaceContractTest {
    class LaunchHost : Activity() {
        var failLaunch = true
        override fun startActivity(intent: Intent) {
            if (failLaunch) throw ActivityNotFoundException("test unavailable app")
        }
    }
    @Test fun unicodeCoordinatesRoundTripWithoutBecomingAnIntent() {
        val place = MapPlace(41.1, 29.0, "İstanbul & Boğaz #1")
        val encoded = MapsPlaceContract.write(Intent(), place)
        assertEquals(place, MapsPlaceContract.read(encoded))
        assertEquals(place, MapsPlaceContract.parseGeo(place.geoUri().toString()))
        assertEquals("geo", place.geoUri().scheme)
        assertNull(encoded.component)
    }

    @Test fun invalidCoordinatePairsAndTypesNeverBecomePins() {
        fun intent() = Intent().putExtra(MapsPlaceContract.PROTOCOL, 1)
        assertNull(MapsPlaceContract.read(intent().putExtra(MapsPlaceContract.LATITUDE, 3.0)))
        for (lat in listOf(Double.NaN, Double.POSITIVE_INFINITY, 90.001, -90.001)) {
            assertNull(MapsPlaceContract.read(intent().putExtra(MapsPlaceContract.LATITUDE, lat).putExtra(MapsPlaceContract.LONGITUDE, 0.0)))
        }
        assertNull(MapsPlaceContract.read(intent().putExtra(MapsPlaceContract.LATITUDE, 0.0).putExtra(MapsPlaceContract.LONGITUDE, 181.0)))
        assertNull(MapsPlaceContract.read(intent().putExtra(MapsPlaceContract.LATITUDE, "40").putExtra(MapsPlaceContract.LONGITUDE, 30.0)))
        assertEquals(MapPlace(-90.0, -180.0), MapsPlaceContract.read(MapsPlaceContract.write(Intent(), MapPlace(-90.0, -180.0))))
    }

    @Test fun missingAndFutureVersionsAreRejected() {
        val valid = MapsPlaceContract.write(Intent(), MapPlace(query = "Boston"))
        assertNotNull(MapsPlaceContract.read(valid))
        valid.putExtra(MapsPlaceContract.PROTOCOL, 2)
        assertNull(MapsPlaceContract.read(valid))
        valid.removeExtra(MapsPlaceContract.PROTOCOL)
        assertNull(MapsPlaceContract.read(valid))
    }

    @Test fun mapsPickerAndShareWireFormatAcceptsCleanUnicodeLabels() {
        // Literal names mirror the independent Maps sender, rather than using Ripple's encoder.
        val result = Intent("com.plasticbuild.ripple.action.OPEN_PLACE")
            .putExtra("app.vela.extra.PROTOCOL_VERSION", 1)
            .putExtra("app.vela.extra.LATITUDE", 41.1)
            .putExtra("app.vela.extra.LONGITUDE", 29.0)
            .putExtra("app.vela.extra.LABEL", "İstanbul  Harbor")
            .putExtra("app.vela.extra.MODE", "browse")
        assertEquals(MapPlace(41.1, 29.0, "İstanbul  Harbor"), MapsPlaceContract.read(result))
        assertEquals(MapsPlaceContract.read(result), PlaceShareActivity.incoming(result))
        result.putExtra("app.vela.extra.LABEL", "Harbor\u0085North")
        assertNull(MapsPlaceContract.read(result))
    }

    @Test fun queriesAreBoundedAndEncodedLiterally() {
        val place = MapPlace(query = "Boston & q=London #test")
        assertEquals(place, MapsPlaceContract.parseGeo(place.geoUri().toString()))
        assertEquals(1, place.geoUri().toString().count { it == '?' })
        val valid = MapsPlaceContract.write(Intent(), place)
        valid.putExtra(MapsPlaceContract.QUERY, "a".repeat(501))
        assertNull(MapsPlaceContract.read(valid))
        valid.putExtra(MapsPlaceContract.QUERY, "a\u0000b")
        assertNull(MapsPlaceContract.read(valid))
    }

    @Test fun browseAndNavigateAreExplicitDifferentModes() {
        val place = MapPlace(query = "Boston")
        val browse = MapsBridge.openIntent(place, false)
        val navigate = MapsBridge.openIntent(place, true)
        assertEquals(MapsPlaceContract.OPEN_PLACE, browse.action)
        assertEquals("app.vela", browse.`package`)
        assertEquals("browse", browse.getStringExtra(MapsPlaceContract.MODE))
        assertEquals("navigate", navigate.getStringExtra(MapsPlaceContract.MODE))
        assertEquals(place, MapsPlaceContract.read(browse))
        assertEquals(place, MapsPlaceContract.read(navigate))
        navigate.putExtra(MapsPlaceContract.MODE, "run-command")
        assertNull(MapsPlaceContract.read(navigate))
    }

    @Test fun sharesAreDataEvenWhenTheirTextLooksLikeACommand() {
        val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "navigate to Boston")
        assertEquals(MapPlace(query = "navigate to Boston"), PlaceShareActivity.incoming(share))
        assertNull(PlaceShareActivity.incoming(Intent("unrelated.action").putExtras(share)))
        assertNull(PlaceShareActivity.incoming(Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_TEXT, "Boston")))
    }

    @Test fun mapsHandoffsReuseTheExistingTaskWithoutClearingItsRoot() {
        val place = MapPlace(40.0, -70.0, "Harbor")
        val required = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        for (request in listOf(MapsBridge.openIntent(place, false), MapsBridge.openIntent(place, true), MapsBridge.legacyIntent(place))) {
            assertEquals("app.vela", request.`package`)
            assertEquals(required, request.flags and required)
            assertEquals(0, request.flags and (Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
        }
        assertEquals(place.geoUri(), MapsBridge.legacyIntent(place).data)
    }

    @Test fun geoSharePreservesLabelAndCoordinatesWithoutUsingPhoneLocation() {
        val pin = MapPlace(40.0, -70.0, "Harbor")
        assertEquals(pin, MapsPlaceContract.fromSharedText(pin.referenceText()))
        assertEquals(MapPlace(query = "123 Main Street, Boston"), MapsPlaceContract.fromSharedText("123 Main Street,\nBoston"))
        assertNull(MapsPlaceContract.fromSharedText("a".repeat(2049)))
        assertNull(MapsPlaceContract.fromSharedText("geo:91,0"))
        assertNull(MapsPlaceContract.fromSharedText("geo:NaN,0"))
    }

    @Test fun malformedUriNeverEscapesItsScheme() {
        assertNull(MapsPlaceContract.parseGeo("intent://open#Intent;scheme=geo;end"))
        assertNull(MapsPlaceContract.parseGeo("https://example.com/?q=40,30"))
        assertNull(MapsPlaceContract.parseGeo("geo:0,0?q="))
        assertNull(MapsPlaceContract.parseGeo("geo:0,0?q=40,30(bad%00label)"))
        assertNotNull(MapsPlaceContract.parseGeo("geo:0,0?q=Some%20Place"))
    }

    @Test fun openingPreparedLocalChatLeavesPlaceUnsent() {
        val place = MapPlace(40.0, -70.0, "Harbor")
        val url = requireNotNull(MapsBridge.prepareDraft(RuntimeEnvironment.getApplication(), place))
        val chat = requireNotNull(LumoSupport.conversation(url))
        try {
            chat.start() // The visible native chat calls start; an empty selection must still not submit.
            assertEquals(place.referenceText(), chat.draft)
            assertTrue(chat.messages.isEmpty())
            assertFalse(chat.busy)
            assertTrue(chat.stagedAttachments.isEmpty())
        } finally {
            chat.draft = ""
            LumoSupport.closeSearchConversation(url)
        }
    }

    @Test fun bundledStyleAttributionDecodesAsUnicodeWithoutMojibake() {
        val text = RuntimeEnvironment.getApplication().assets.open("ripple-maps-liberty.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val source = JSONObject(text).getJSONObject("sources").getJSONObject("openmaptiles")
        val attribution = source.getString("attribution")
        assertTrue(attribution.contains("\u00a9"))
        assertTrue(attribution.contains("\u00b7"))
        assertFalse(attribution.contains("\u00c2"))
        assertEquals("https://tiles.openfreemap.org/planet", source.getString("url"))
    }

    @Test fun chatReferenceRoundsOnlyVisibleCoordinatesAndIgnoresDeviceNumberLocale() {
        val previous = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            val point = MapPlace(38.544906499999996, -121.74051680000001, "Davis")
            val precise = point.geoUri()
            val draft = point.referenceText()
            assertTrue(draft.contains("geo:38.544906,-121.740517?q="))
            assertFalse(draft.contains("499999996"))
            assertEquals(precise, point.geoUri())
            val parsed = MapsPlaceContract.fromSharedText(draft)!!
            assertEquals(point.latitude!!, parsed.latitude!!, 0.000001)
            assertEquals(point.longitude!!, parsed.longitude!!, 0.000001)
        } finally { java.util.Locale.setDefault(previous) }
    }

    @Test fun bundledStyleUsesSupportedNotoGlyphStacksAndLiveTiles() {
        val style = JSONObject(RuntimeEnvironment.getApplication().assets.open("ripple-maps-liberty.json").bufferedReader().use { it.readText() })
        assertEquals("https://tiles.openfreemap.org/fonts/{fontstack}/{range}.pbf", style.getString("glyphs"))
        val supported = setOf("Noto Sans Regular", "Noto Sans Italic", "Noto Sans Bold")
        val layers = style.getJSONArray("layers")
        var labels = 0
        for (index in 0 until layers.length()) {
            val fonts = layers.getJSONObject(index).optJSONObject("layout")?.optJSONArray("text-font") ?: continue
            labels++
            for (font in 0 until fonts.length()) assertTrue(supported.contains(fonts.getString(font)))
        }
        assertEquals(23, labels)
    }

    @Test fun directMapsButtonClearsFailedLeaseAndHoldsSuccessfulLeaseUntilReturn() {
        ExternalActivityGuard.resetForTest()
        val host = Robolectric.buildActivity(LaunchHost::class.java).setup()
        try {
            shadowOf(host.get().packageManager).addResolveInfoForIntent(
                Intent(Intent.ACTION_VIEW, MapPlace(query = "Boston").geoUri()),
                ResolveInfo().apply { activityInfo = ActivityInfo().apply {
                    packageName = "org.test.maps"; name = "org.test.maps.MapActivity"
                } })
            MapsBridge.open(host.get(), MapPlace(query = "Boston"), false)
            assertFalse(ExternalActivityGuard.trackingVisibility)
            host.get().failLaunch = false
            MapsBridge.open(host.get(), MapPlace(query = "Boston"), true)
            assertTrue(ExternalActivityGuard.blocksActivation)
            host.pause().stop().start().resume()
            assertFalse(ExternalActivityGuard.trackingVisibility)
        } finally {
            host.pause().stop().destroy()
            ExternalActivityGuard.resetForTest()
        }
    }
}
