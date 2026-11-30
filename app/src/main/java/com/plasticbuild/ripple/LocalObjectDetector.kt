package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

internal data class ObjectDetectionBox(val label: String, val confidence: Float,
    val left: Float, val top: Float, val right: Float, val bottom: Float)
internal data class ObjectDetectionResult(val width: Int, val height: Int,
    val boxes: List<ObjectDetectionBox>, val elapsedMs: Long, val inferenceMs: Long = 0)

/** Bundled, single-photo detector. No Play services model download, GPU or resident model. */
internal object LocalObjectDetector {
    const val MODEL = "object-detection/efficientdet-lite0-int8.tflite"
    const val LABELS = "object-detection/labelmap.txt"
    const val MAX_RESULTS = 25
    const val SCORE_THRESHOLD = .5f
    const val INPUT_SIZE = 320
    private val lock = Mutex()
    private val inputQueue = DetectorInputQueue(lock)
    private val sessions = AtomicInteger()
    internal val activeSessions: Int get() = sessions.get()

    /** Borrowed input is never recycled; all request-owned resources close before returning. */
    suspend fun detect(context: Context, bitmap: Bitmap): ObjectDetectionResult {
        if (!ObjectDetectionSettings.enabled(context)) throw IOException("Object detection is disabled in Local AI settings.")
        requirePhoto(bitmap)
        return detectQueued(context, create = { bitmap }, release = {})
    }

    /** Only this request's working copy is decoded and recycled inside existing detector admission. */
    internal suspend fun detectOwned(context: Context, decode: () -> Bitmap): ObjectDetectionResult =
        detectQueued(context, create = decode, release = { it.recycle() })

    private fun requirePhoto(bitmap: Bitmap) {
        if (bitmap.isRecycled || bitmap.width !in 1..8192 || bitmap.height !in 1..8192 ||
            bitmap.width.toLong() * bitmap.height > 16_777_216)
            throw IOException("Choose a smaller photo for object detection.")
    }

    private suspend fun detectQueued(context: Context, create: () -> Bitmap,
        release: (Bitmap) -> Unit): ObjectDetectionResult {
        if (!ObjectDetectionSettings.enabled(context)) throw IOException("Object detection is disabled in Local AI settings.")
        val profile = ObjectDetectionSettings.profile(context)
        val started = SystemClock.elapsedRealtime()
        return withTimeout(if (profile == ObjectDetectionSettings.Profile.FAST) 15_000L else 30_000L) {
            inputQueue.run(create = {
                if (!ObjectDetectionSettings.enabled(context)) throw IOException("Object detection was disabled.")
                create()
            }, release = release) { bitmap ->
                if (!ObjectDetectionSettings.enabled(context)) throw IOException("Object detection was disabled.")
                requirePhoto(bitmap)
                val width = bitmap.width; val height = bitmap.height
                sessions.incrementAndGet()
                try {
                    context.assets.openFd(profile.asset).use { descriptor ->
                        FileInputStream(descriptor.fileDescriptor).use { stream ->
                            val mapped = stream.channel.map(FileChannel.MapMode.READ_ONLY, descriptor.startOffset, descriptor.declaredLength)
                            Interpreter(mapped, Interpreter.Options().setNumThreads(2).setUseNNAPI(false)
                                .setUseXNNPACK(true).setCancellable(true)).use { engine ->
                                engine.allocateTensors()
                                requireContract(engine, profile.inputSize)
                                val labels = context.assets.open(LABELS).bufferedReader().use { it.readLines() }
                                if (labels.size != 90) throw IOException("The bundled object labels do not match the model.")
                                val input = DetectorPixelInput.fromBitmap(bitmap, profile.inputSize)
                                val locations = ByteBuffer.allocateDirect(MAX_RESULTS * 4 * 4).order(ByteOrder.nativeOrder())
                                val categories = ByteBuffer.allocateDirect(MAX_RESULTS * 4).order(ByteOrder.nativeOrder())
                                val scores = ByteBuffer.allocateDirect(MAX_RESULTS * 4).order(ByteOrder.nativeOrder())
                                val count = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
                                interrupted()
                                engine.runForMultipleInputsOutputs(arrayOf(input), mapOf(0 to locations, 1 to categories, 2 to scores, 3 to count))
                                interrupted()
                                val inference = (engine.lastNativeInferenceDurationNanoseconds ?: 0L) / 1_000_000
                                val boxes = decode(locations, categories, scores, count.getFloat(0), labels)
                                ObjectDetectionResult(width, height, boxes, SystemClock.elapsedRealtime() - started, inference)
                            }
                        }
                    }
                } catch (error: IllegalArgumentException) {
                    throw IOException("This photo could not be analyzed by the object detector.", error)
                } finally { sessions.decrementAndGet() }
            }
        }.also { currentCoroutineContext().ensureActive() }
    }

    private fun requireContract(engine: Interpreter, inputSize: Int) {
        if (engine.inputTensorCount != 1 || engine.outputTensorCount != 4 ||
            engine.getInputTensor(0).dataType() != DataType.UINT8 ||
            !engine.getInputTensor(0).shape().contentEquals(intArrayOf(1, inputSize, inputSize, 3)))
            throw IOException("The bundled object model input is incompatible.")
        val expected = listOf(intArrayOf(1, MAX_RESULTS, 4), intArrayOf(1, MAX_RESULTS), intArrayOf(1, MAX_RESULTS), intArrayOf(1))
        val names = listOf("StatefulPartitionedCall:3", "StatefulPartitionedCall:2", "StatefulPartitionedCall:1", "StatefulPartitionedCall:0")
        expected.forEachIndexed { index, shape ->
            val tensor = engine.getOutputTensor(index)
            if (tensor.dataType() != DataType.FLOAT32 || !tensor.shape().contentEquals(shape) || tensor.name() != names[index])
                throw IOException("The bundled object model output is incompatible.")
        }
    }

    /** Mapping is pinned to the model's embedded location/category/score/count metadata. */
    internal fun decode(locations: ByteBuffer, categories: ByteBuffer, scores: ByteBuffer,
        count: Float, labels: List<String>): List<ObjectDetectionBox> {
        if (!count.isFinite() || count < 0 || count > MAX_RESULTS || count != count.roundToInt().toFloat())
            throw IOException("The object detector returned invalid results.")
        return (0 until count.toInt()).mapNotNull { i ->
            val score = scores.getFloat(i * 4); val category = categories.getFloat(i * 4)
            if (!score.isFinite() || score !in SCORE_THRESHOLD..1f || !category.isFinite() ||
                category < 0 || category >= labels.size || category != category.roundToInt().toFloat()) return@mapNotNull null
            val label = labels[category.toInt()]
            if (label.isBlank() || label == "???") return@mapNotNull null
            val coordinates = FloatArray(4) { locations.getFloat((i * 4 + it) * 4) }
            if (coordinates.any { !it.isFinite() }) return@mapNotNull null
            val top = coordinates[0].coerceIn(0f, 1f); val left = coordinates[1].coerceIn(0f, 1f)
            val bottom = coordinates[2].coerceIn(0f, 1f); val right = coordinates[3].coerceIn(0f, 1f)
            if (right <= left || bottom <= top) return@mapNotNull null
            ObjectDetectionBox(label, score, left, top, right, bottom)
        }
    }
    private fun interrupted() { if (Thread.currentThread().isInterrupted) throw InterruptedException() }
}
