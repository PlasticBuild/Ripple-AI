package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.OcrProfiles
import com.plasticbuild.ripple.PdfOcrSettings
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PdfOcrSettingsInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "pdf-ocr-settings-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    @After fun cleanup() { names.forEach { base.deleteSharedPreferences(prefix + it) } }

    @Test fun pdfEngineDefaultsToTesseractAndChangesIndependentlyOfCircleRecognition() {
        OcrProfiles.select(isolated, OcrProfiles.QUALITY)
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) { PdfOcrSettingsControls() }
        } } }
        compose.onNodeWithTag("pdf-ocr-tesseract").assertIsSelected()
        PdfOcrSettings.choices.filter { it != PdfOcrSettings.Engine.TESSERACT }.forEach { engine ->
            compose.onNodeWithTag("pdf-ocr-${engine.id}").performScrollTo().performClick().assertIsSelected()
            compose.onNodeWithTag("pdf-ocr-tesseract").assertIsNotSelected()
            compose.runOnIdle {
                assertEquals(engine, PdfOcrSettings.selected(isolated))
                assertEquals(OcrProfiles.QUALITY, OcrProfiles.selected(isolated))
            }
        }
        compose.onNodeWithTag("pdf-ocr-tesseract").performScrollTo().performClick().assertIsSelected()
        compose.runOnIdle {
            assertEquals(PdfOcrSettings.Engine.TESSERACT, PdfOcrSettings.selected(isolated))
            assertEquals(OcrProfiles.QUALITY, OcrProfiles.selected(isolated))
        }
    }
}
