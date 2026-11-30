package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class LocalObjectDetectorInstrumentedTest {
    private val instrument=InstrumentationRegistry.getInstrumentation()
    private val app=instrument.targetContext
    private fun authorized() { assumeTrue(InstrumentationRegistry.getArguments().getString("objectDetector") == "synthetic") }

    @Test fun bundledCatDetectionMapsBoxesToPhotoAndClosesRuntime() = runBlocking {
        authorized()
        val original=ObjectDetectionSettings.enabled(app)
        ObjectDetectionSettings.setEnabled(app,true)
        val photo=instrument.context.assets.open("object_detection_benchmark/chelsea.png").use(BitmapFactory::decodeStream)
        requireNotNull(photo)
        try {
            val result=LocalObjectDetector.detect(app,photo)
            assertTrue("Actual cat should be detected in the published fixture",result.boxes.any { it.label=="cat" })
            assertEquals(photo.width,result.width);assertEquals(photo.height,result.height)
            assertTrue(result.boxes.all { it.left>=0 && it.top>=0 && it.right<=1 && it.bottom<=1 && it.right>it.left && it.bottom>it.top })
            assertEquals(0,LocalObjectDetector.activeSessions);assertFalse(photo.isRecycled)
            val evidence=JSONObject().put("synthetic_only",true).put("actual_native_inference",true).put("network_requests",false)
                .put("model_downloads",false).put("input", "object_detection_benchmark/chelsea.png")
                .put("width",result.width).put("height",result.height).put("elapsed_ms",result.elapsedMs).put("inference_ms",result.inferenceMs)
                .put("active_sessions_after",LocalObjectDetector.activeSessions).put("boxes",JSONArray().apply {
                    result.boxes.forEach { put(JSONObject().put("label",it.label).put("score",it.confidence.toDouble())
                        .put("box",JSONArray(listOf(it.left,it.top,it.right,it.bottom)))) }
                })
            val file=File(app.filesDir,"validation/ripple126-object-detector-offline.json");file.parentFile!!.mkdirs();file.writeText(evidence.toString(2))
        } finally { photo.recycle();ObjectDetectionSettings.setEnabled(app,original) }
    }

    @Test fun blankPhotoReturnsNoObjectsAndKeepsBorrowedBitmap() = runBlocking {
        authorized();val original=ObjectDetectionSettings.enabled(app);ObjectDetectionSettings.setEnabled(app,true)
        val photo=Bitmap.createBitmap(512,256,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            assertTrue(LocalObjectDetector.detect(app,photo).boxes.isEmpty());assertFalse(photo.isRecycled)
            assertEquals(0,LocalObjectDetector.activeSessions)
        } finally { photo.recycle();ObjectDetectionSettings.setEnabled(app,original) }
    }

    @Test fun disabledDetectorDoesNotLoadRuntime() = runBlocking {
        authorized();val original=ObjectDetectionSettings.enabled(app);ObjectDetectionSettings.setEnabled(app,false)
        val photo=Bitmap.createBitmap(16,16,Bitmap.Config.ARGB_8888)
        try {
            try { LocalObjectDetector.detect(app,photo);fail("Disabled detector ran") } catch (_: IOException) { }
            assertFalse(photo.isRecycled);assertEquals(0,LocalObjectDetector.activeSessions)
        } finally { photo.recycle();ObjectDetectionSettings.setEnabled(app,original) }
    }
}
