package com.plasticbuild.ripple

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RustImageKernelsTest {
    private open class Boundary(override val available: Boolean = true) : ImageKernelBoundary {
        override fun medianRows(input: IntArray, width: Int, height: Int, start: Int, rows: Int, output: IntArray) = true
        override fun whiteRgb(input: IntArray, count: Int, output: ByteArray, offset: Int) = true
    }
    @Test fun missingBridgeUsesOriginalAlgorithmWithoutChangingInput() = runBlocking<Unit> {
        val input = intArrayOf(0x12345678); val original = input.copyOf(); var calls = 0
        val result = RustImageKernels.median(input, 1, 1, { calls++; input.copyOf() }, Boundary(false))
        assertEquals(1, calls); assertArrayEquals(original, input); assertArrayEquals(original, result)
        val rgb = ByteArray(3); RustImageKernels.packWhiteRgb(intArrayOf(0x8071c20d.toInt()),1,rgb,0,Boundary(false))
        assertArrayEquals(byteArrayOf(183.toByte(),224.toByte(),133.toByte()),rgb)
    }
    @Test fun missingSymbolDiscardsPartialOutputAndRegeneratesWholeFallback() = runBlocking<Unit> {
        val input = IntArray(17) { it }; var calls = 0; var fallback = 0
        val native = object : Boundary() {
            override fun medianRows(input: IntArray,width: Int,height: Int,start: Int,rows: Int,output: IntArray): Boolean {
                calls++; output[start] = -99
                if (calls == 2) throw UnsatisfiedLinkError("synthetic missing symbol")
                return true
            }
        }
        val output = RustImageKernels.median(input,1,17,{fallback++;input.copyOf()},native)
        assertEquals(2,calls); assertEquals(1,fallback); assertArrayEquals(IntArray(17){it},output)
        assertArrayEquals(IntArray(17){it},input)
    }
    @Test fun cancellationAtFirstBandStopsBeforeSecondNativeCallOrPublication() = runBlocking<Unit> {
        var calls=0; var published=false; var fallback=false; lateinit var task: Job
        val native=object : Boundary() {
            override fun medianRows(input: IntArray,width: Int,height: Int,start: Int,rows: Int,output: IntArray): Boolean {
                calls++; task.cancel(); return true
            }
        }
        task=launch(start=CoroutineStart.LAZY) {
            RustImageKernels.median(IntArray(33),1,33,{fallback=true;IntArray(33)},native)
            published=true
        }
        task.start(); task.join()
        assertTrue(task.isCancelled); assertEquals(1,calls); assertFalse(fallback); assertFalse(published)
    }
    @Test fun invalidDimensionsAndDestinationRangesNeverEnterNativeOrFallback() = runBlocking<Unit> {
        var calls=0
        val native=object : Boundary() {
            override fun medianRows(input: IntArray,width: Int,height: Int,start: Int,rows: Int,output: IntArray): Boolean {calls++;return true}
            override fun whiteRgb(input: IntArray,count: Int,output: ByteArray,offset: Int): Boolean {calls++;return true}
        }
        for ((w,h) in listOf(0 to 1,4097 to 1,4096 to 4096,2 to 1)) {
            assertTrue(runCatching { RustImageKernels.median(intArrayOf(1),w,h,{calls++;intArrayOf(1)},native) }.exceptionOrNull() is IllegalArgumentException)
        }
        for ((count,offset) in listOf(0 to 0,2 to 0,1 to -1,1 to Int.MAX_VALUE,1 to 1)) {
            assertTrue(runCatching {RustImageKernels.packWhiteRgb(intArrayOf(1),count,ByteArray(3),offset,native)}.exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals(0,calls)
    }
    @Test fun nativeValidationFailureCannotPublishOrSilentlyRunFallback() = runBlocking<Unit> {
        var fallback=false
        val native=object : Boundary() {
            override fun medianRows(input: IntArray,width: Int,height: Int,start: Int,rows: Int,output: IntArray) = false
        }
        assertTrue(runCatching {RustImageKernels.median(intArrayOf(1),1,1,{fallback=true;intArrayOf(1)},native)}.exceptionOrNull() is IllegalStateException)
        assertFalse(fallback)
    }
}
