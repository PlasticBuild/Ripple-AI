package com.plasticbuild.ripple

import android.app.DownloadManager
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import org.junit.Rule
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SpanishFreshDownloadFixTest {
    @get:Rule val compose = createComposeRule()

    private fun checkQa() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(BuildConfig.DEBUG && app.packageName == "com.plasticbuild.ripple.app.fix85qa")
        assumeTrue(InstrumentationRegistry.getArguments().getString("spanishDownload") == "true")
    }

    private fun children(view: View): List<View> = if (view !is ViewGroup) listOf(view) else
        listOf(view) + (0 until view.childCount).flatMap { children(view.getChildAt(it)) }

    private fun showSpanish(verb: String) {
        lateinit var packs: LanguagePackView
        compose.setContent {
            AndroidView(factory = { c -> LanguagePackView(c).apply { packs = this; expand(true) } })
        }
        compose.runOnIdle { children(packs).filterIsInstance<EditText>().single().setText("espanol") }
        val target = "$verb Spanish language pack"
        compose.waitUntil(30_000) {
            compose.runOnIdle { children(packs).filterIsInstance<Button>().any {
                it.isShown && it.isEnabled && it.contentDescription == target
            } }
        }
        compose.runOnIdle {
            val visible = children(packs).filterIsInstance<Button>().filter { it.isShown }
            assertEquals(target, visible.single().contentDescription)
            assertTrue(visible.single().performClick())
        }
    }

    @Test fun offlineAttemptFailsCleanly() {
        checkQa()
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(LanguagePacks.list(app).any { it.tag == "es" && it.installed })
        showSpanish("Download")
        compose.waitUntil(20_000) { !LanguagePacks.busy() }
        assertTrue(LanguagePacks.error(app, "es").contains("Wi-Fi"))
    }

    @Test fun alreadyInstalledTranslatesOffline() {
        checkQa()
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(LanguagePacks.list(app).any { it.tag == "es" && it.installed })
        assertTrue(LanguagePacks.error(app, "es").isEmpty())
        val translator = TranslationEngine.prepare(app, "es", "en") { }
        try {
            val result = Tasks.await(translator.translate("El perro duerme en casa."), 30, TimeUnit.SECONDS)
            assertTrue(result.contains("dog", ignoreCase = true))
        } finally { translator.close() }
    }

    @Test fun spanishInstallsAndTranslatesLocally() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        assumeTrue(BuildConfig.DEBUG && app.packageName == "com.plasticbuild.ripple.app.fix85qa")
        assumeTrue(InstrumentationRegistry.getArguments().getString("spanishDownload") == "true")
        assertFalse(LanguagePacks.list(app).any { it.tag == "es" && it.installed })
        val started = SystemClock.elapsedRealtime()
        if (InstrumentationRegistry.getArguments().getString("requireRetry") == "true") {
            assertTrue(LanguagePacks.error(app, "es").contains("Wi-Fi"))
            showSpanish("Retry")
        } else assertTrue(LanguagePacks.install(app, "es"))
        while (LanguagePacks.busy() && SystemClock.elapsedRealtime() - started < 120_000) Thread.sleep(500)
        val installed = LanguagePacks.list(app).any { it.tag == "es" && it.installed }
        val manager = app.getSystemService(DownloadManager::class.java)
        val states = mutableListOf<String>()
        manager?.query(DownloadManager.Query())?.use { c ->
            while (c.moveToNext()) {
                val uri = Uri.parse(c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_URI)))
                if (uri.host == "redirector.gvt1.com" && uri.path?.contains("/translate/offline/") == true) {
                    fun col(name: String) = c.getLong(c.getColumnIndexOrThrow(name))
                    states += "status=${col(DownloadManager.COLUMN_STATUS)} reason=${col(DownloadManager.COLUMN_REASON)} bytes=${col(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)}"
                }
            }
        }
        runner.sendStatus(2, Bundle().apply {
            putString("spanishResult", "installed=$installed busy=${LanguagePacks.busy()} error=${LanguagePacks.error(app, "es")} downloads=$states")
        })
        assertTrue("Spanish pack did not install: ${LanguagePacks.error(app, "es")}", installed)
        val translator = TranslationEngine.prepare(app, "es", "en") { }
        try {
            val result = Tasks.await(translator.translate("El gato duerme en el jardín."), 30, TimeUnit.SECONDS)
            assertTrue(result.contains("cat", ignoreCase = true))
        } finally { translator.close() }
    }
}

