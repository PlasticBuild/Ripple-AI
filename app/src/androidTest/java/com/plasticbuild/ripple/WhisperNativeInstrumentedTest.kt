package com.plasticbuild.ripple

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Real bundled model/JNI calls against upstream speech, without mic/network or chat writes. */
@RunWith(AndroidJUnit4::class)
class WhisperNativeInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun fixture(): FloatArray {
        val data = InstrumentationRegistry.getInstrumentation().context.assets.open("speech/jfk.wav").use { it.readBytes() }
        val bytes = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        check(String(data,0,4) == "RIFF" && String(data,8,4) == "WAVE")
        var cursor = 12
        while (cursor + 8 <= data.size) {
            val name = String(data,cursor,4)
            val size = bytes.getInt(cursor+4)
            check(size >= 0 && cursor+8+size <= data.size)
            if (name == "fmt ") {
                check(bytes.getShort(cursor+8).toInt() == 1 && bytes.getShort(cursor+10).toInt() == 1)
                check(bytes.getInt(cursor+12) == 16000 && bytes.getShort(cursor+22).toInt() == 16)
            }
            if (name == "data") return FloatArray(size/2) { bytes.getShort(cursor+8+it*2)/32768f }
            cursor += 8+size+(size and 1)
        }
        error("Audio fixture has no PCM data")
    }
    @Test fun bundledEnglishModelTranscribesRealSpeechOffline() {
        val started = SystemClock.elapsedRealtime()
        val model = WhisperModel.ensureBundled(context)
        assertEquals("en", WhisperModelCatalog.bundled.language)
        val handle = WhisperNative.load(model.absolutePath)
        assertTrue(handle != 0L)
        val loaded = SystemClock.elapsedRealtime()
        try {
            val audio = fixture()
            val result = WhisperNative.transcribe(handle,audio,"en").lowercase()
            val decoded = SystemClock.elapsedRealtime()
            assertTrue(result, result.contains("country") && result.contains("you"))
            android.util.Log.i("RippleWhisperTest", "load_ms=${loaded-started} decode_ms=${decoded-loaded} audio_samples=${audio.size}")
            assertTrue("Bounded fixture decode took too long", decoded-loaded < 45_000)
        } finally { WhisperNative.release(handle) }
    }
    @Test fun cancelledHandleAndInvalidAudioCannotProduceATranscript() {
        val handle = WhisperNative.load(WhisperModel.ensureBundled(context).absolutePath)
        assertTrue(handle != 0L)
        try {
            assertEquals("",WhisperNative.transcribe(handle,floatArrayOf(Float.NaN),"en"))
            assertEquals("",WhisperNative.transcribe(handle,FloatArray(16000*31),"en"))
            WhisperNative.cancel(handle)
            assertEquals("",WhisperNative.transcribe(handle,fixture(),"en"))
        } finally { WhisperNative.release(handle) }
        assertEquals("",WhisperNative.transcribe(handle,fixture(),"en"))
    }
    @Test fun cancellingAndReleasingAnInFlightDecodeDoesNotCrashOrReturnOldSpeech() {
        val handle = WhisperNative.load(WhisperModel.ensureBundled(context).absolutePath)
        assertTrue(handle != 0L)
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val result = AtomicReference<String>()
        val failure = AtomicReference<Throwable>()
        val audio = fixture()
        val worker = Thread {
            try { entered.countDown(); result.set(WhisperNative.transcribe(handle,audio,"en")) }
            catch (error: Throwable) { failure.set(error) }
            finally { finished.countDown() }
        }
        worker.start()
        assertTrue(entered.await(1,TimeUnit.SECONDS))
        SystemClock.sleep(100)
        WhisperNative.cancel(handle); WhisperNative.release(handle)
        assertTrue("Cancelled decode kept running",finished.await(10,TimeUnit.SECONDS))
        assertNull(failure.get()); assertEquals("",result.get())
    }
}
