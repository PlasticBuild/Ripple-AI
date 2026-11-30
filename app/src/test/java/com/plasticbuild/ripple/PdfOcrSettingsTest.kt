package com.plasticbuild.ripple

import org.junit.Assert.*
import android.content.Intent
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class PdfOcrSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Test fun defaultAndUnknownStoredValueKeepTheExistingPdfTesseract() {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        prefs.edit().remove(PdfOcrSettings.KEY).commit()
        assertEquals(PdfOcrSettings.Engine.TESSERACT, PdfOcrSettings.selected(app))
        prefs.edit().putString(PdfOcrSettings.KEY, "unknown-engine").commit()
        assertEquals(PdfOcrSettings.Engine.TESSERACT, PdfOcrSettings.selected(app))
    }
    @Test fun everyVisiblePdfChoicePersistsWithoutChangingTheCircleProfile() {
        OcrProfiles.select(app, OcrProfiles.QUALITY)
        PdfOcrSettings.choices.forEach { engine ->
            PdfOcrSettings.select(app, engine)
            assertEquals(engine, PdfOcrSettings.selected(app))
            assertEquals(engine.id, app.getSharedPreferences("circle_custom", 0).getString(PdfOcrSettings.KEY, null))
            assertEquals(OcrProfiles.QUALITY, OcrProfiles.selected(app))
        }
    }
    @Test fun unchangedSelectionDoesNotInvalidateUiAndCircleChangesDoNotSelectPdfEngine() {
        PdfOcrSettings.select(app, PdfOcrSettings.Engine.SCREEN_BALANCED)
        val revision = PdfOcrSettings.revision.value
        PdfOcrSettings.select(app, PdfOcrSettings.Engine.SCREEN_BALANCED)
        OcrProfiles.select(app, OcrProfiles.BALANCED)
        assertEquals(revision, PdfOcrSettings.revision.value)
        assertEquals(PdfOcrSettings.Engine.SCREEN_BALANCED, PdfOcrSettings.selected(app))
    }
    @Test fun legacyFastFutureSelectionMigratesButFrozenLaunchKeepsItsExactReader() {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        prefs.edit().putString(PdfOcrSettings.KEY, "screen-fast").commit()
        assertEquals(PdfOcrSettings.Engine.SCREEN_BALANCED, PdfOcrSettings.selected(app))
        assertEquals("screen-balanced", prefs.getString(PdfOcrSettings.KEY, null))
        assertFalse(PdfOcrSettings.choices.contains(PdfOcrSettings.Engine.SCREEN_FAST))
        assertEquals(PdfOcrSettings.Engine.SCREEN_FAST, PdfOcrSettings.forLaunch("screen-fast"))
        PdfOcrSettings.select(app, PdfOcrSettings.Engine.SCREEN_FAST)
        assertEquals(PdfOcrSettings.Engine.SCREEN_BALANCED, PdfOcrSettings.selected(app))
    }
    @Test fun screenFastPreferenceMigratesToAutoWithoutSelectingPdfAuto() {
        val prefs = app.getSharedPreferences("circle_custom", 0)
        prefs.edit().putString(OcrProfiles.KEY, OcrProfiles.FAST).putString(PdfOcrSettings.KEY, "tesseract").commit()
        assertEquals(OcrProfiles.AUTO, OcrProfiles.selected(app))
        assertEquals(OcrProfiles.AUTO, prefs.getString(OcrProfiles.KEY, null))
        assertEquals(PdfOcrSettings.Engine.TESSERACT, PdfOcrSettings.selected(app))
        assertNull(PdfOcrSettings.Engine.fromId("screen-auto"))
        assertThrows(IllegalArgumentException::class.java) { PdfOcrSettings.forLaunch("screen-auto") }
    }
    @Test fun explicitCopyProfileRejectsUnknownValuesWithoutChangingAnyPreference() {
        OcrProfiles.select(app, OcrProfiles.QUALITY)
        assertThrows(IllegalArgumentException::class.java) { CopyOcr.recognize(app, null, "unknown") }
        assertEquals(emptyList<OcrWord>(), CopyOcr.recognize(app, null, OcrProfiles.FAST))
        assertEquals(OcrProfiles.QUALITY, OcrProfiles.selected(app))
        assertEquals(OcrProfiles.FAST, PdfOcrSettings.Engine.SCREEN_FAST.profile)
        assertEquals(OcrProfiles.BALANCED, PdfOcrSettings.Engine.SCREEN_BALANCED.profile)
        assertEquals(OcrProfiles.QUALITY, PdfOcrSettings.Engine.SCREEN_QUALITY.profile)
        assertNull(PdfOcrSettings.Engine.TESSERACT.profile)
    }
    @Test fun frozenLaunchExtraIgnoresLaterSettingsButInvalidSuppliedIdsFailClosed() {
        PdfOcrSettings.select(app, PdfOcrSettings.Engine.SCREEN_BALANCED)
        val extra = PdfOcrSettings.selected(app).id
        PdfOcrSettings.select(app, PdfOcrSettings.Engine.SCREEN_QUALITY)
        assertEquals(PdfOcrSettings.Engine.SCREEN_BALANCED, PdfOcrSettings.forLaunch(extra))
        assertEquals(PdfOcrSettings.Engine.TESSERACT, PdfOcrSettings.forLaunch(null))
        assertThrows(IllegalArgumentException::class.java) { PdfOcrSettings.forLaunch("unknown") }
        assertThrows(IllegalArgumentException::class.java) { PdfOcrSettings.forLaunch("") }
        assertEquals(PdfOcrSettings.Engine.TESSERACT, PdfOcrSettings.fromLaunchIntent(Intent()))
        assertThrows(IllegalArgumentException::class.java) {
            PdfOcrSettings.fromLaunchIntent(Intent().putExtra(OfflinePdfWorkspace.EXTRA_OCR_ENGINE, null as String?))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PdfOcrSettings.fromLaunchIntent(Intent().putExtra(OfflinePdfWorkspace.EXTRA_OCR_ENGINE, 1))
        }
    }
}
