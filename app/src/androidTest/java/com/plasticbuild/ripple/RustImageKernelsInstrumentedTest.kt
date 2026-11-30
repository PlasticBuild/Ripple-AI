package com.plasticbuild.ripple

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.random.Random

/** Real packaged JNI parity; no model, network, capture or permission authority. */
@RunWith(AndroidJUnit4::class)
class RustImageKernelsInstrumentedTest {
    @Test fun packagedMedianMatchesOriginalAtBordersAlphaAndSixteenRowSeams() = runBlocking<Unit> {
        assertTrue(RustCoreNative.available)
        for ((w,h) in listOf(1 to 1,1 to 33,2 to 2,17 to 16,31 to 17,33 to 33,768 to 33)) {
            val rng=Random(56); val input=IntArray(w*h) {rng.nextInt()}; val original=input.copyOf()
            val expected=AssistantImageUtilities.median(input,w,h)
            val actual=RustImageKernels.median(input,w,h,{error("Real JNI required")})
            assertArrayEquals(expected,actual); assertArrayEquals(original,input)
        }
    }
    @Test fun packagedRgbMatchesEveryAlphaAndWritesOnlyOwnedDestinationRange() {
        assertTrue(RustCoreNative.available)
        val input=IntArray(256) {(it shl 24) or 0x71c20d}; val output=ByteArray(770) {42}
        assertTrue(RustImageNative.whiteRgb(input,input.size,output,1))
        for (a in 0..255) for ((i,c) in listOf(0x71,0xc2,0x0d).withIndex())
            assertEquals(((c*a+255*(255-a))/255).toByte(),output[1+a*3+i])
        assertEquals(42.toByte(),output[0]); assertEquals(42.toByte(),output[769])
    }
    @Test fun packagedNativeRejectsAliasingOverboundsAndWrongLengthsWithoutWrites() {
        assertTrue(RustCoreNative.available)
        val input=IntArray(4) {it}; val output=IntArray(4) {-7}
        for ((w,h,start,rows) in listOf(listOf(0,1,0,1),listOf(2,2,-1,1),listOf(2,2,0,17),
            listOf(4096,4096,0,1),listOf(Int.MAX_VALUE,Int.MAX_VALUE,0,1),listOf(2,2,2,1))) {
            assertFalse(RustImageNative.medianRows(input,w,h,start,rows,output)); assertArrayEquals(IntArray(4){-7},output)
        }
        assertFalse(RustImageNative.medianRows(input,2,2,0,2,input)); assertArrayEquals(IntArray(4){it},input)
        val rgb=ByteArray(12) {9}
        assertFalse(RustImageNative.whiteRgb(input,4,rgb,Int.MAX_VALUE))
        assertFalse(RustImageNative.whiteRgb(input,5,rgb,0))
        assertFalse(RustImageNative.whiteRgb(input,4,rgb,-1)); assertArrayEquals(ByteArray(12){9},rgb)
    }
    @Test fun imageToolReturnsIndependentBitmapWithExactMedianPixelsAndOriginalIntact() = runBlocking<Unit> {
        assertTrue(RustCoreNative.available)
        val original=android.graphics.Bitmap.createBitmap(17,17,android.graphics.Bitmap.Config.ARGB_8888)
        try {
            val input=IntArray(17*17) {0xff304050.toInt()}; input[8*17+8]=0xffffffff.toInt()
            original.setPixels(input,0,17,0,0,17,17)
            val result=AssistantImageUtilities.transform(original,AssistantImageUtilities.Plan(AssistantImageUtilities.Operation.DENOISE))
            try {
                val actual=IntArray(input.size); result.getPixels(actual,0,17,0,0,17,17)
                assertArrayEquals(AssistantImageUtilities.median(input,17,17),actual)
                assertEquals(0xffffffff.toInt(),original.getPixel(8,8)); assertNotSame(original,result)
            } finally {result.recycle()}
        } finally {original.recycle()}
    }
}
