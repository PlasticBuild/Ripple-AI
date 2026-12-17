package com.plasticbuild.ripple

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Tests the same selected-text panel opened by CopyTextOverlayManager, using only synthetic text. */
@RunWith(AndroidJUnit4::class)
class SelectedTextTranslationBuild59InstrumentedTest {
    @Test fun selectedTextPanelTranslatesSpanishAndKeepsEnglish() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val target = when {
            args.getString("b59SelectedTranslation") == "qa59-explicit" -> "com.plasticbuild.ripple.qa59"
            args.getString("post82Translation") == "direct-qa" -> "com.plasticbuild.ripple.app.direct161qa"
            else -> null
        }
        assumeTrue(target != null)
        assertEquals(target, instrumentation.targetContext.packageName)
        assertTrue(BuildConfig.DEBUG)
        assertNull("No active captured screen may be used by this synthetic fixture", ScreenProcessing.current())
        val report = JSONArray()
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            for (source in listOf("Hola, buenos días. El gato está durmiendo en el jardín.", "The cat is sleeping in the garden.")) {
                lateinit var panel: TextTranslation.Panel
                val opened = CountDownLatch(1)
                scenario.onActivity { activity -> panel = TextTranslation.Panel(activity, source); panel.show(); opened.countDown() }
                assertTrue(opened.await(10, TimeUnit.SECONDS))
                try {
                    // The existing engine may prepare the public Spanish pack on this online QA device.
                    panel.worker.join(330_000)
                    assertFalse("Selected-text translation exceeded its model-preparation deadline", panel.worker.isAlive)
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        val translated = panel.translated.orEmpty()
                        report.put(JSONObject().put("source", source).put("translation", translated)
                            .put("status", panel.status.text.toString()).put("retryNeeded", panel.retryNeeded))
                        assertFalse(panel.busy); assertFalse(panel.retryNeeded)
                        assertTrue(panel.copyButton.isEnabled && panel.searchButton.isEnabled)
                        if (source.startsWith("Hola")) {
                            assertTrue(translated.contains("cat", true) && translated.contains("garden", true))
                            assertNotEquals(source, translated)
                        } else assertEquals(source, translated)
                    }
                } finally {
                    scenario.onActivity { panel.dialog.dismiss() }
                    panel.worker.join(5_000)
                    assertFalse(panel.worker.isAlive)
                    instrumentation.sendStatus(2, Bundle().apply { putString("ripple59SelectedTranslation", report.toString()) })
                }
            }
        }
    }
}

