package com.plasticbuild.ripple.maps

import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MapCoordinatePrecisionTest {
    @Test fun formattingNeverRoundsThePlaceOrItsExternalHandoff() {
        val original = MapPlace(38.544906499999996, -121.740515512345, "Synthetic pin")
        val intentBefore = MapsPlaceContract.write(Intent(), original)
        val geoBefore = original.geoUri()
        assertEquals("38.544906, -121.740516", MapCoordinateDisplay.format(original.latitude!!, original.longitude!!))
        val handoff = MapsPlaceContract.read(MapsPlaceContract.write(Intent(), original))!!
        assertEquals(original, handoff)
        assertEquals(original.latitude!!.toBits(), handoff.latitude!!.toBits())
        assertEquals(original.longitude!!.toBits(), handoff.longitude!!.toBits())
        assertEquals(intentBefore.getDoubleExtra(MapsPlaceContract.LATITUDE, Double.NaN).toBits(), handoff.latitude!!.toBits())
        assertEquals(geoBefore, original.geoUri())
        assertEquals(original, MapsPlaceContract.parseGeo(geoBefore.toString()))
    }
}
