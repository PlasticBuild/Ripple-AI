package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Explicit synthetic paired test pipeline; startup and model inference excluded. */
@RunWith(AndroidJUnit4::class)
class ImageKernelComparisonInstrumentedTest {
    private val variant = "rust"
    private fun requireOptIn() {
        check(InstrumentationRegistry.getArguments().getString("imageKernelBenchmark") == "synthetic")
        assertTrue(RustCoreNative.available)
        assertTrue(RustImageNative.medianRows(intArrayOf(0xff123456.toInt()),1,1,0,1,IntArray(1)))
        assertTrue(RustImageNative.whiteRgb(intArrayOf(0xff123456.toInt()),1,ByteArray(3),0))
    }
    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun counter(key: String): Long? = runCatching { Debug.getRuntimeStat(key)?.toLong() }.getOrNull()
    private fun fixture(w: Int,h: Int): ByteArray {
        val bitmap=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
        try {
            val pixels=IntArray(w*h) {i ->
                val x=i%w;val y=i/w;val a=if((x/32+y/32)%5==0)128 else 255
                val gray=if(i%97==0)255 else (x/16+y/16)%128
                (a shl 24) or (gray shl 16) or (((gray*3)%256) shl 8) or ((gray*7)%256)
            }
            bitmap.setPixels(pixels,0,w,0,0,w,h)
            return ByteArrayOutputStream().use {check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it));it.toByteArray()}
        } finally {bitmap.recycle()}
    }
    // Test-only mirror of LocalVisionRuntime.decodeImage's unchanged Android
    // preparation. Both variants use this exact bounds/MIME/sample/scale path;
    // only their final packing call differs. No model load/inference is timed.
    private suspend fun visionBytes(input: ByteArray, pack: suspend (Bitmap) -> ByteArray): ByteArray {
        val bounds=BitmapFactory.Options().apply {inJustDecodeBounds=true}
        BitmapFactory.decodeByteArray(input,0,input.size,bounds)
        require(bounds.outWidth in 1..20_000 && bounds.outHeight in 1..20_000 && bounds.outWidth.toLong()*bounds.outHeight<=100_000_000L)
        require(bounds.outMimeType in setOf("image/jpeg","image/png","image/webp"))
        var sample=1
        while(maxOf(bounds.outWidth,bounds.outHeight)/sample>768*2)sample*=2
        val options=BitmapFactory.Options().apply {inSampleSize=sample;inPreferredConfig=Bitmap.Config.ARGB_8888}
        val decoded=BitmapFactory.decodeByteArray(input,0,input.size,options) ?: error("Synthetic decode failed")
        var scaled:Bitmap?=null
        try {
            val longest=maxOf(decoded.width,decoded.height)
            val bitmap=if(longest>768) {
                val ratio=768.0/longest
                Bitmap.createScaledBitmap(decoded,maxOf(1,(decoded.width*ratio).toInt()),maxOf(1,(decoded.height*ratio).toInt()),true).also {scaled=it}
            } else decoded
            return pack(bitmap)
        } finally {if(scaled!==decoded)scaled?.recycle();decoded.recycle()}
    }
    private class MemorySampler : AutoCloseable {
        val active=AtomicBoolean(true);val peakPssKb=AtomicLong();val peakNativeBytes=AtomicLong();val peakJavaBytes=AtomicLong()
        private fun sample() {
            peakPssKb.accumulateAndGet(Debug.getPss(),::maxOf)
            peakNativeBytes.accumulateAndGet(Debug.getNativeHeapAllocatedSize(),::maxOf)
            val r=Runtime.getRuntime();peakJavaBytes.accumulateAndGet(r.totalMemory()-r.freeMemory(),::maxOf)
        }
        private val thread=Thread({while(active.get()){sample();Thread.sleep(20)}},"synthetic-image-metrics")
        init {sample();thread.start()}
        override fun close() {active.set(false);thread.join();sample()}
    }
    private fun report(name: String,width: Int,height: Int,input: ByteArray,work: () -> ByteArray) {
        val results=JSONArray();var digest: String?=null
        repeat(3) {ordinal ->
            // No explicit GC/warmup. First sample is retained separately from subsequent samples.
            val memory=MemorySampler()
            val baselinePssKb=Debug.getPss();val baselineNativeBytes=Debug.getNativeHeapAllocatedSize()
            val allocatedBefore=counter("art.gc.bytes-allocated");val gcBefore=counter("art.gc.gc-count")
            val started=SystemClock.elapsedRealtimeNanos();var elapsed=0L;var allocatedAfter:Long?=null;var gcAfter:Long?=null
            val output=try {work()} finally {
                elapsed=SystemClock.elapsedRealtimeNanos()-started
                allocatedAfter=counter("art.gc.bytes-allocated");gcAfter=counter("art.gc.gc-count");memory.close()
            }
            val hash=sha(output);if(digest==null)digest=hash else assertEquals(digest,hash)
            results.put(JSONObject().put("ordinal",ordinal).put("firstMeasuredSample",ordinal==0)
                .put("elapsedNs",elapsed).put("outputBytes",output.size).put("outputSha256",hash)
                .put("sampledPeakPssKb",memory.peakPssKb.get()).put("sampledPeakNativeAllocatedBytes",memory.peakNativeBytes.get())
                .put("baselinePssKb",baselinePssKb).put("baselineNativeAllocatedBytes",baselineNativeBytes)
                .put("sampledPeakJavaUsedBytes",memory.peakJavaBytes.get())
                .put("artAllocatedBytesDelta",allocatedBefore?.let{before->allocatedAfter?.minus(before)} ?: JSONObject.NULL)
                .put("artGcCountDelta",gcBefore?.let{before->gcAfter?.minus(before)} ?: JSONObject.NULL))
        }
        val record=JSONObject().put("schema",1).put("variant",variant).put("case",name)
            .put("width",width).put("height",height).put("inputBytes",input.size).put("inputSha256",sha(input))
            .put("startupIncluded",false).put("modelInferenceIncluded",false).put("samples",results)
            .put("memoryScope","20ms process PSS/native/Java sampling; observed peak, not guaranteed true peak. ART allocation delta includes instrumentation/sampler and concurrent process work.")
        InstrumentationRegistry.getInstrumentation().sendStatus(2,Bundle().apply {putString("ImageKernelBenchmark",record.toString())})
    }
    @Test fun pairedDenoiseDecodeTransformAndPngEncode() = runBlocking<Unit> {
        requireOptIn()
        for (side in listOf(768,2048)) {
            val input=fixture(side,side)
            report("denoise-decode-transform-png",side,side,input) {
                val bitmap=BitmapFactory.decodeByteArray(input,0,input.size) ?: error("Synthetic decode failed")
                try {
                    val output=runBlocking {AssistantImageUtilities.transform(bitmap,AssistantImageUtilities.Plan(AssistantImageUtilities.Operation.DENOISE))}
                    try {ByteArrayOutputStream().use {check(output.compress(Bitmap.CompressFormat.PNG,100,it));it.toByteArray()}}
                    finally {output.recycle()}
                } finally {bitmap.recycle()}
            }
        }
    }
    @Test fun pairedVisionDecodeScaleAndWhiteRgbPacking() = runBlocking<Unit> {
        requireOptIn()
        for (side in listOf(768,2048)) {
            val input=fixture(side,side)
            report("vision-decode-scale-white-rgb",side,side,input) {
                runBlocking {visionBytes(input) {bitmap -> RustImageKernels.whiteRgb(bitmap)}}
            }
            // Separates 32-row Android getPixels batching from the Rust language/JNI effect.
            val kotlinOnly=object : ImageKernelBoundary {
                override val available=false
                override fun medianRows(input:IntArray,width:Int,height:Int,start:Int,rows:Int,output:IntArray)=error("not entered")
                override fun whiteRgb(input:IntArray,count:Int,output:ByteArray,offset:Int)=error("not entered")
            }
            report("vision-batched-kotlin-control",side,side,input) {
                runBlocking {visionBytes(input) {bitmap -> RustImageKernels.whiteRgb(bitmap,kotlinOnly)}}
            }
        }
    }
    
}
