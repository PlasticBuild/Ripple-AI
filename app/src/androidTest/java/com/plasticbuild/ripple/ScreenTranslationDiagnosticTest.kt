package com.plasticbuild.ripple

import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

/** Explicit diagnostic: only a bundled synthetic image is read or logged; no user captures. */
@RunWith(AndroidJUnit4::class)
class ScreenTranslationDiagnosticTest {
    @Test fun compareMixedScreenWithDirectTurkishTranslation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        assumeTrue("Pass translationDiagnostic=true to run the synthetic translation diagnostic",
            InstrumentationRegistry.getArguments().getString("translationDiagnostic") == "true")
        val network = app.getSystemService(ConnectivityManager::class.java)
        assumeTrue("Run this diagnostic offline so missing packs cannot start downloads",
            network?.getNetworkCapabilities(network.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true)
        TranslationEngine.initialize(app)
        assertTrue("Install the Turkish translation pack before running this offline diagnostic",
            Tasks.await(RemoteModelManager.getInstance().isModelDownloaded(
                TranslateRemoteModel.Builder(TranslateLanguage.TURKISH).build()), 20, TimeUnit.SECONDS))

        val image = instrumentation.context.assets.open("cts-test-screen.png").use(BitmapFactory::decodeStream)
            ?: error("Bundled synthetic fixture could not be decoded")
        lateinit var session: ScreenTranslator.Session
        instrumentation.runOnMainSync {
            session = ScreenTranslator.Session(app, image, Runnable {})
            session.start()
        }
        val report = JSONObject().put("fixture", "cts-test-screen.png")
            .put("width", image.width).put("height", image.height)
        try {
            // Session.start creates its own worker; never block ML Tasks on the main thread.
            session.worker.join(180_000)
            assertFalse("Synthetic screen translation exceeded three minutes", session.worker.isAlive)
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                report.put("stage", session.stage).put("status", session.lastStatus)
                    .put("retryNeeded", session.retryNeeded)
                    .put("failure", session.lastFailure?.javaClass?.simpleName)
                    .put("recognized", regions(session.recognized.orEmpty()))
                    .put("localOriginals", regions(session.localOriginals))
                    .put("localResults", regions(session.localResults))
            }
            val identifier = LanguageIdentification.getClient(LanguageIdentificationOptions.Builder().setConfidenceThreshold(.01f).build())
            val translator = Translation.getClient(TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.TURKISH).setTargetLanguage(TranslateLanguage.ENGLISH).build())
            try {
                val inputs = linkedSetOf(EXACT, "sakali test etmek", "Sakalı test etmek.", "Merhaba dünya. Bugün hava çok güzel.")
                session.recognized.orEmpty().filter { it.original.contains("test", ignoreCase = true) && it.original.contains("etmek", ignoreCase = true) }
                    .forEach { inputs += it.original }
                val comparisons = JSONArray()
                for (text in inputs) {
                    val candidates = Tasks.await(identifier.identifyPossibleLanguages(text), 20, TimeUnit.SECONDS)
                    val raw = JSONArray().apply { candidates.forEach { put(JSONObject().put("language", it.languageTag).put("confidence", it.confidence)) } }
                    val direct = Tasks.await(translator.translate(text), 30, TimeUnit.SECONDS)
                    comparisons.put(JSONObject().put("source", text).put("candidates", raw)
                        .put("resolvedLanguage", TranslationLanguages.resolve(candidates, text)).put("directTurkishToEnglish", direct))
                    assertTrue("Direct translation returned empty output for the synthetic phrase", direct.isNotBlank())
                }
                report.put("comparisons", comparisons)
            } finally { identifier.close(); translator.close() }
            val matched = session.recognized.orEmpty().any { it.original.trim() == EXACT }
            report.put("exactTurkishRecognized", matched)
            report.put("testOnlyResult", session.localResults.any {
                it.original.contains("etmek", ignoreCase = true) && it.translated.trim().equals("test", ignoreCase = true)
            })
            assertTrue("OCR did not retain the exact Turkish phrase; inspect the synthetic report", matched)
        } finally {
            // This report contains only hard-coded test content, never captured app text.
            File(app.cacheDir, "cts-translation-diagnostic.json").writeText(report.toString(2))
            report.optJSONArray("recognized")?.let { Log.i(TAG, "Synthetic recognized: $it") }
            report.optJSONArray("localResults")?.let { Log.i(TAG, "Synthetic translations: $it") }
            report.optJSONArray("comparisons")?.let { Log.i(TAG, "Synthetic direct comparison: $it") }
            instrumentation.runOnMainSync { session.close() }
            // In the timeout case let the interrupted worker release its image first.
            session.worker?.join(5_000)
            if (session.worker?.isAlive != true) image.recycle()
        }
    }

    private fun regions(values: List<ScreenTranslator.Region>) = JSONArray().apply {
        values.forEach { region -> put(JSONObject()
            .put("source", region.original).put("translation", region.translated)
            .put("language", region.language).put("block", region.block).put("script", region.script)
            .put("box", JSONArray(listOf(region.box.left, region.box.top, region.box.right, region.box.bottom)))) }
    }

    companion object {
        private const val TAG = "CTSTranslationDiagnostic"
        private const val EXACT = "sakalı test etmek"
    }
}
