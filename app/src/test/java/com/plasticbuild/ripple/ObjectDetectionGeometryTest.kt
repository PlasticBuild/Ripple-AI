package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ObjectDetectionGeometryTest {
    private fun floats(vararg values: Float) = ByteBuffer.allocate(25 * 4 * 4).order(ByteOrder.nativeOrder()).apply {
        values.forEach { putFloat(it) }; rewind()
    }
    @Test fun locationOrderMapsYxyxToNormalizedXyxy() {
        val result = LocalObjectDetector.decode(floats(.2f,.1f,.8f,.7f), floats(0f), floats(.9f),1f,listOf("cat"))
        assertEquals(ObjectDetectionBox("cat",.9f,.1f,.2f,.7f,.8f),result.single())
    }
    @Test fun partialBoxesClampToPhotoInsteadOfExpandingAcrossScreen() {
        val box=LocalObjectDetector.decode(floats(-.1f,.2f,1.2f,.8f), floats(0f), floats(.8f),1f,listOf("cat")).single()
        assertEquals(0f,box.top);assertEquals(1f,box.bottom);assertEquals(.2f,box.left);assertEquals(.8f,box.right)
    }
    @Test fun uncertainInvalidAndPlaceholderCategoriesAreNotInventedAsObjects() {
        assertTrue(LocalObjectDetector.decode(floats(0f,0f,1f,1f), floats(0f), floats(.49f),1f,listOf("cat")).isEmpty())
        assertTrue(LocalObjectDetector.decode(floats(0f,0f,1f,1f), floats(1f), floats(.9f),1f,listOf("cat")).isEmpty())
        assertTrue(LocalObjectDetector.decode(floats(0f,0f,1f,1f), floats(0f), floats(.9f),1f,listOf("???")).isEmpty())
    }
    @Test fun nonfiniteReversedAndZeroAreaBoxesAreDropped() {
        for(location in listOf(floatArrayOf(Float.NaN,0f,1f,1f),floatArrayOf(.8f,0f,.2f,1f),floatArrayOf(0f,.5f,1f,.5f)))
            assertTrue(LocalObjectDetector.decode(floats(*location),floats(0f),floats(.9f),1f,listOf("cat")).isEmpty())
        assertTrue(LocalObjectDetector.decode(floats(0f,0f,1f,1f),floats(Float.NaN),floats(.9f),1f,listOf("cat")).isEmpty())
    }
    @Test fun invalidCountsFailClosed() {
        for(count in listOf(-1f,26f,Float.NaN,1.5f)) {
            try { LocalObjectDetector.decode(floats(),floats(),floats(),count,listOf("cat"));fail("Invalid count accepted") }
            catch (_: java.io.IOException) { }
        }
    }
    @Test fun emptyDetectionHasNoInventedLabel() {
        assertTrue(LocalObjectDetector.decode(floats(),floats(),floats(),0f,listOf("cat")).isEmpty())
    }
}
