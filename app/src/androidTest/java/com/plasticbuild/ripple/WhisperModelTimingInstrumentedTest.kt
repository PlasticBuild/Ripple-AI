package com.plasticbuild.ripple

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Explicit benchmark only: supply the verified Build121 model in our private test cache. */
@RunWith(AndroidJUnit4::class)
class WhisperModelTimingInstrumentedTest {
    @Test fun sameEnglishRecordingAcrossPreviousAndCurrentSpeechDefaults() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val old = File(context.cacheDir, "speech-benchmark/tiny121.bin")
        assertTrue("Stage the baseline model before explicitly running this benchmark", old.isFile)
        val digest = old.inputStream().use { input ->
            val hash = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            while (true) { val n = input.read(buffer); if (n < 0) break; hash.update(buffer, 0, n) }
            hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        assertEquals("818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7", digest)
        val data = instrumentation.context.assets.open("speech/jfk.wav").use { it.readBytes() }
        val bytes = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        var cursor = 12
        var audio: FloatArray? = null
        while (cursor + 8 <= data.size) {
            val size = bytes.getInt(cursor + 4)
            check(size >= 0 && cursor + 8 + size <= data.size)
            if (String(data, cursor, 4) == "data") {
                audio = FloatArray(size / 2) { bytes.getShort(cursor + 8 + it * 2) / 32768f }; break
            }
            cursor += 8 + size + (size and 1)
        }
        val pcm = requireNotNull(audio)
        val current = WhisperModel.ensureBundled(context)
        // Alternate the order to limit warm-cache/scheduling bias. No microphone or network.
        val runs = listOf(Triple("121-auto", old, "auto"), Triple("122-en", current, "en"),
            Triple("122-en", current, "en"), Triple("121-auto", old, "auto"))
        runs.forEachIndexed { index, (name, file, language) ->
            val loadedAt = SystemClock.elapsedRealtime()
            val handle = WhisperNative.load(file.absolutePath)
            assertTrue(handle != 0L)
            val decodeAt = SystemClock.elapsedRealtime()
            try {
                val text = WhisperNative.transcribe(handle, pcm, language).lowercase()
                val completedAt = SystemClock.elapsedRealtime()
                assertTrue(text, text.contains("country") && text.contains("you"))
                assertTrue("Bounded speech decode exceeded 45 seconds", completedAt - decodeAt < 45000)
                android.util.Log.i("RippleWhisperTiming", "run=$index model=$name load_ms=${decodeAt-loadedAt} decode_ms=${completedAt-decodeAt} samples=${pcm.size}")
            } finally { WhisperNative.release(handle) }
        }
        pcm.fill(0f)
    }
}
