package com.plasticbuild.ripple.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Debug
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Opt-in follow-up using the public checker; original build110 diagnostic remains unchanged. */
@RunWith(AndroidJUnit4::class)
class QrCheckpointDiagnosticTest {
    private val payload = "https://example.invalid/synthetic-qr-control"
    private val rows = JSONArray()

    @Test(timeout = 150_000) fun measuresCheckpointCancellationAndUnchangedControlResults() {
        assumeTrue("Explicit diagnostic: -e qrCheckpointDiagnostic true",
            InstrumentationRegistry.getArguments().getString("qrCheckpointDiagnostic") == "true")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val report = JSONObject().put("diagnostic", "qr-checkpoint-cancellation")
            .put("versionCode", context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode)
            .put("fixtures", "Synthetic1080x1920 opaque-white phone image; optional centered384px QR")
            .put("cases", rows).put("completed", false)
            .put("limits", "Three calls maximum;40s wait/call. Cancellation timing is observed, not required to be immediate. Worker CPU is total only; residual CPU is not inferred.")
        try {
            val normal = measure("no_qr_baseline", knownQr = false, cancel = false)
            assertEquals(0, normal.getJSONArray("results").length())
            val canceled = measure("no_qr_cancel_requested", knownQr = false, cancel = true)
            if (canceled.getBoolean("cancelWhileScanCallActiveConfirmed")) {
                assertEquals("A canceled scan must throw; empty results are not cancellation", "cancelled", canceled.getString("scannerOutcome"))
                assertTrue(canceled.isNull("results"))
            } else {
                assertEquals("complete", canceled.getString("scannerOutcome"))
                assertEquals(normal.getJSONArray("results").toString(), canceled.getJSONArray("results").toString())
            }
            val control = measure("known_qr_control", knownQr = true, cancel = false)
            assertEquals(1, control.getJSONArray("results").length())
            assertEquals(payload, control.getJSONArray("results").getJSONObject(0).getString("text"))
            val bounds = control.getJSONArray("results").getJSONObject(0).getJSONArray("bounds")
            listOf(410.0, 830.0, 670.0, 1090.0).forEachIndexed { index, expected ->
                assertEquals("Same exact build110 control geometry", expected, bounds.getDouble(index), 0.0)
            }
            report.put("cancellationPropagatedObserved", canceled.optString("scannerOutcome") == "cancelled")
            report.put("completed", true)
        } catch (failure: Throwable) {
            report.put("failure", failure.javaClass.simpleName).put("failureMessage", failure.message?.take(400))
            throw failure
        } finally {
            val output = File(context.filesDir, "validation/qr-checkpoint-diagnostic111.json")
            output.parentFile!!.mkdirs()
            output.writeText(report.toString(2))
            android.util.Log.i("QrCheckpointDiagnostic", report.toString())
        }
    }

    private fun measure(name: String, knownQr: Boolean, cancel: Boolean): JSONObject {
        val bitmap = fixture(knownQr)
        var transferred = false
        try {
            return measureWorker(name, knownQr, cancel, bitmap) { transferred = true }
        } finally {
            // Covers digest, setup and allocation exceptions before a worker owns cleanup.
            if (!transferred && !bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun measureWorker(name: String, knownQr: Boolean, cancel: Boolean,
                              bitmap: Bitmap, transferCleanup: () -> Unit): JSONObject {
        val entered = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val owned = AtomicBoolean()
        val lock = Any()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var active = false
        var startedAt = 0L
        var endedAt = 0L
        var cpuStartedAt = 0L
        var cpuEndedAt = 0L
        var cancelAt = 0L
        var unchanged = false
        var failure: Throwable? = null
        var cancellation: CancellationException? = null
        var completedNormally = false
        var results = emptyList<QrResultWithBounds>()
        val record = JSONObject().put("name", name).put("width", 1080).put("height", 1920)
            .put("expectedQr", knownQr).put("cancelRequested", false).put("scanReturned", false)
        rows.put(record)
        var handedOff = false
        try {
        val generation = bitmap.generationId
        val digest = pixelDigest(bitmap)
        record.put("pixelSha256ArgbBigEndian", digest)
        assertEquals(if (knownQr) "c27bbabd88d4a233c369783879df6189b384a3f5d75b43c56ad68d37312b1e2f"
            else "598ddbfa658eaf70a2e0c50fa12f914c28a4496bbb150a21d6d77d73b0d8c55d", digest)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            owned.set(true)
            cpuStartedAt = Debug.threadCpuTimeNanos()
            try {
                synchronized(lock) { active = true; startedAt = SystemClock.elapsedRealtimeNanos() }
                entered.countDown()
                val workerContext = currentCoroutineContext()
                results = QrScanner.scanBitmapAll(bitmap) { workerContext.ensureActive() }
                completedNormally = true
            } catch (stopped: CancellationException) {
                cancellation = stopped
            } catch (error: Throwable) {
                failure = error
            } finally {
                endedAt = SystemClock.elapsedRealtimeNanos()
                cpuEndedAt = Debug.threadCpuTimeNanos()
                synchronized(lock) { active = false }
                unchanged = !bitmap.isRecycled && bitmap.width == 1080 && bitmap.height == 1920 &&
                    bitmap.config == Bitmap.Config.ARGB_8888 && bitmap.generationId == generation
                bitmap.recycle() // Only this worker knows the real scan call has returned.
                returned.countDown()
            }
        }
        job.invokeOnCompletion {
            // A cancellation before dispatch never entered the scanner or transferred bitmap ownership.
            if (!owned.get()) { bitmap.recycle(); returned.countDown() }
        }
        handedOff = true
        transferCleanup()
        job.start()
        try {
            assertTrue("Scanner worker did not enter within3s", entered.await(3, TimeUnit.SECONDS))
            if (cancel) {
                // This wait is independent of the scan coroutine, so cancellation cannot skip cleanup.
                if (!returned.await(25, TimeUnit.MILLISECONDS)) synchronized(lock) {
                    if (active) {
                        cancelAt = SystemClock.elapsedRealtimeNanos()
                        job.cancel(CancellationException("Synthetic diagnostic cancellation"))
                    }
                }
            }
            record.put("cancelRequested", cancelAt > 0)
            val completed = returned.await(40, TimeUnit.SECONDS)
            record.put("scanReturned", completed)
            assertTrue("Scanner exceeded40s diagnostic wait; worker retains bitmap until its actual return", completed)
            assertTrue("Scan did not enter", startedAt > 0)
            record.put("wallMs", (endedAt - startedAt) / 1_000_000.0)
                .put("workerCpuMs", (cpuEndedAt - cpuStartedAt) / 1_000_000.0)
                .put("elapsedStartNs", startedAt).put("elapsedEndNs", endedAt)
                .put("workerCpuStartNs", cpuStartedAt).put("workerCpuEndNs", cpuEndedAt)
                .put("cancelRequestedElapsedNs", if (cancelAt > 0) cancelAt else JSONObject.NULL)
                .put("sourceUnchangedBeforeRecycle", unchanged)
                .put("coroutineCancelled", job.isCancelled)
            val confirmed = cancelAt > startedAt && cancelAt < endedAt
            record.put("cancelWhileScanCallActiveConfirmed", confirmed)
            record.put("cancellationObservation", when {
                !cancel -> "baseline_no_cancellation"
                cancelAt == 0L -> "inconclusive_completed_before_cancellation_request"
                !confirmed -> "inconclusive_call_return_overlapped_cancellation_request"
                else -> "cancel_requested_between_wrapper_entry_and_actual_return"
            })
            if (confirmed) record.put("postCancelWallMs", (endedAt - cancelAt) / 1_000_000.0)
            record.put("scannerOutcome", when {
                cancellation != null -> "cancelled"
                failure != null -> "failed"
                completedNormally -> "complete"
                else -> "incomplete"
            })
            record.put("results", if (!completedNormally) JSONObject.NULL else JSONArray().apply { results.forEach { found ->
                put(JSONObject().put("text", found.rawText).apply { found.bounds?.let { bounds ->
                    put("bounds", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)))
                } })
            } })
            failure?.let { throw AssertionError("Scanner call failed", it) }
            if (!cancel && cancellation != null) throw AssertionError("Control unexpectedly canceled", cancellation)
            assertTrue("Scanner modified or recycled caller source", unchanged)
            assertTrue("Worker CPU timer unavailable", cpuStartedAt >= 0L && cpuEndedAt >= cpuStartedAt)
            return record
        } finally {
            job.cancel()
            scope.cancel()
            // Never recycle from this thread on timeout: a synchronous decode may still read it.
            // Its own finally will release the bitmap after real completion; no next case starts.
        }
        } finally {
            scope.cancel()
            if (!handedOff) bitmap.recycle()
        }
    }

    /** Streaming digest of actual fixture pixels; no second full-screen pixel allocation. */
    private fun pixelDigest(bitmap: Bitmap): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val row = IntArray(bitmap.width)
        val bytes = ByteArray(bitmap.width * 4)
        repeat(bitmap.height) { y ->
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            row.forEachIndexed { x, pixel ->
                repeat(4) { byte -> bytes[x * 4 + byte] = (pixel ushr (24 - byte * 8)).toByte() }
            }
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun fixture(knownQr: Boolean): Bitmap {
        val bitmap = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            if (knownQr) {
                val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 384, 384)
                val pixels = IntArray(384 * 384) { index -> if (matrix[index % 384, index / 384]) Color.BLACK else Color.WHITE }
                bitmap.setPixels(pixels, 0, 384, (1080 - 384) / 2, (1920 - 384) / 2, 384, 384)
            }
            return bitmap
        } catch (failure: Throwable) { bitmap.recycle(); throw failure }
    }
}
