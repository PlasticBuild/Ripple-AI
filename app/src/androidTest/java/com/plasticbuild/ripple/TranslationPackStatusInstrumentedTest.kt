package com.plasticbuild.ripple

import android.app.DownloadManager
import android.net.Uri
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Reports only status and byte counts for the isolated test app's public ML Kit downloads. */
@RunWith(AndroidJUnit4::class)
class TranslationPackStatusInstrumentedTest {
    @Test fun reportPackState() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        assumeTrue(BuildConfig.DEBUG && app.packageName == "com.plasticbuild.ripple.app.idleqa")
        val manager = requireNotNull(app.getSystemService(DownloadManager::class.java))
        val rows = mutableListOf<String>()
        manager.query(DownloadManager.Query())?.use { c ->
            while (c.moveToNext()) {
                val uri = Uri.parse(c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_URI)) ?: continue)
                if (uri.host != "redirector.gvt1.com" || uri.path?.startsWith("/edgedl/translate/offline/") != true) continue
                fun number(col: String) = c.getLong(c.getColumnIndexOrThrow(col))
                val status = number(DownloadManager.COLUMN_STATUS)
                val reason = number(DownloadManager.COLUMN_REASON)
                val bytes = number(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val total = number(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                rows += "status=$status reason=$reason bytes=$bytes total=$total"
                assertTrue(status > 0)
            }
        }
        runner.sendStatus(2, Bundle().apply { putString("translationPackageStatus", rows.joinToString("; ").ifEmpty { "No matching rows" }) })
    }
    @Test fun selectedEnglishWorksWhileSpanishIsDownloadingOrPaused() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        assumeTrue(BuildConfig.DEBUG && app.packageName == "com.plasticbuild.ripple.app.idleqa")
        val english = "The cat is sleeping in the garden."
        androidx.test.core.app.ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            lateinit var panel: TextTranslation.Panel
            scenario.onActivity { panel = TextTranslation.Panel(it, english); panel.show() }
            try {
                panel.worker.join(30_000)
                runner.waitForIdleSync()
                scenario.onActivity {
                    org.junit.Assert.assertEquals(english, panel.translated)
                    assertTrue(panel.copyButton.isEnabled && panel.searchButton.isEnabled && !panel.retryNeeded)
                }
            } finally {
                scenario.onActivity { panel.dialog.dismiss() }
            }
        }
    }

    @Test fun stalledPackOffersRetryPromptly() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        assumeTrue(BuildConfig.DEBUG && app.packageName == "com.plasticbuild.ripple.app.idleqa")
        val manager = requireNotNull(app.getSystemService(DownloadManager::class.java))
        val stalled = manager.query(DownloadManager.Query().setFilterByStatus(DownloadManager.STATUS_PAUSED))?.use { cursor ->
            var found = false
            while (cursor.moveToNext()) {
                val uri = cursor.getString(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_URI)) ?: continue
                if (TranslationEngine.matchesPack(Uri.parse(uri),"es","en") &&
                    cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)) == 0L) found = true
            }
            found
        }
        assumeTrue(stalled == true)
        val start = android.os.SystemClock.elapsedRealtime()
        androidx.test.core.app.ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            lateinit var panel: TextTranslation.Panel
            scenario.onActivity { panel = TextTranslation.Panel(it, "Hola, buenos días. El gato está durmiendo en el jardín."); panel.show() }
            try {
                panel.worker.join(27_000)
                runner.waitForIdleSync()
                scenario.onActivity {
                    val elapsed = android.os.SystemClock.elapsedRealtime() - start
                    runner.sendStatus(2, Bundle().apply { putString("translationRecovery", "elapsedMs=$elapsed retry="+panel.retryNeeded+" status="+panel.status.text) })
                    assertTrue("Model wait was not released", !panel.busy && !panel.worker.isAlive)
                    if (panel.retryNeeded) {
                        assertTrue(panel.status.text.contains("language", true) || panel.status.text.contains("Wi-Fi"))
                        assertTrue(panel.retryButton.isShown && panel.retryButton.isEnabled && !panel.copyButton.isEnabled)
                    } else assertTrue(panel.translated.contains("garden", true))
                }
            } finally {
                scenario.onActivity { panel.dialog.dismiss() }
            }
        }
    }
    /** Explicit QA-only single language check. Never touch a removed or already installed pack. */
    @Test fun individualSpanishSetupWithoutTheBulkLibrary() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        assumeTrue(BuildConfig.DEBUG && app.packageName == "com.plasticbuild.ripple.app.idleqa")
        assumeTrue(InstrumentationRegistry.getArguments().getString("individualSpanish") == "true")
        assumeTrue(!OfflinePacks.ready(app) && !OfflinePacks.isUserRemoved(app, "es"))
        val before = LanguagePacks.list(app).filter { it.installed }.map { it.tag }.toSet()
        assumeTrue("es" !in before)
        val start = android.os.SystemClock.elapsedRealtime()
        assertTrue(LanguagePacks.install(app, "es"))
        while (LanguagePacks.busy() && android.os.SystemClock.elapsedRealtime()-start < 75_000L) Thread.sleep(500)
        val after = LanguagePacks.list(app).filter { it.installed }.map { it.tag }.toSet()
        val error = LanguagePacks.error(app, "es").replace(Regex("https?://\\S+"), "[endpoint]").take(180)
        runner.sendStatus(2, Bundle().apply {
            putString("individualSpanish", "elapsedMs="+(android.os.SystemClock.elapsedRealtime()-start)+
                " busy="+LanguagePacks.busy()+" verified="+("es" in after)+" error="+error)
        })
        assertTrue("Existing packs must be preserved", after.containsAll(before))
        assertTrue("No other model should be fetched", (after-before).all { it == "es" })
        assertTrue("Spanish is not yet installed in this QA package", "es" in after)
    }
}
