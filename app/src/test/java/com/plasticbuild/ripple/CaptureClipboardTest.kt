package com.plasticbuild.ripple

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.provider.ContactsContract
import com.plasticbuild.ripple.data.BitmapRepository
import com.plasticbuild.ripple.utils.QrActions
import com.plasticbuild.ripple.utils.QrResult
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CaptureClipboardTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val clipboard get() = app.getSystemService(ClipboardManager::class.java)
    private lateinit var image: Bitmap
    private fun value() = clipboard.primaryClip!!.getItemAt(0).text.toString()
    private fun sensitive() = clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true

    @Before fun setup() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        image = Bitmap.createBitmap(32, 48, Bitmap.Config.ARGB_8888)
        BitmapRepository.setScreenshot(image, app)
        clipboard.setPrimaryClip(ClipData.newPlainText("before", "keep"))
    }

    @After fun cleanup() {
        BitmapRepository.clear()
        image.recycle()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
    }

    @Test fun tableAndFormulaKeepLiteralFormattingAndOnlySuccessfulCopiesCanEnableTheOptInSave() {
        val table = "Items\tAmount\r\nمجموع\t001.23\n"
        assertTrue(CaptureClipboard.copySelection(app, image, "Table · TSV", table, false))
        assertEquals(table, value())
        assertFalse(sensitive())
        assertNull(BitmapRepository.captureRegion(image))
        ScreenImageSavePreferences.setCopyTextAutomatic(app, true)
        val formula = "\\frac{a}{b}"
        assertTrue(CaptureClipboard.copySelection(app, image, "LaTeX", formula, true))
        assertTrue(sensitive())
        assertEquals(formula, value())
        assertNotNull(BitmapRepository.captureRegion(image))
    }

    @Test fun ghostOffCannotUndoThePrivacyOfAnExistingCaptureOrTranslation() {
        val processor = ScreenProcessing(app, image, local = { emptyList() }, allowPassivePreparation = false)
        try {
            assertFalse(processor.privateClipboard())
            BitmapRepository.setGhost(image, true)
            BitmapRepository.setGhost(image, false)
            assertTrue(processor.privateClipboard())
            assertFalse("Clipboard privacy cannot change provider routing", processor.privateCapture())
            assertTrue(CaptureClipboard.copySelection(app, image, "Captured text", "hello", false))
            assertTrue(sensitive())
            assertNull(BitmapRepository.captureRegion(image))
        } finally { processor.close() }
    }

    @Test fun currentGhostDefaultAlsoSuppressesAnOlderPublicClipboardPreview() {
        GhostPreferences.setKeepOn(app, true)
        assertTrue(CaptureClipboard.copySelection(app, image, "Copied text", "abc", false))
        assertTrue(sensitive())
    }

    @Test fun missingDeniedAndStaleCopiesAreRecoverableAndNeverAcceptAutoSave() {
        ScreenImageSavePreferences.setCopyTextAutomatic(app, true)
        for (deny in listOf(false, true)) {
            val restricted = object : ContextWrapper(app) {
                override fun getSystemService(name: String): Any? {
                    if (name != Context.CLIPBOARD_SERVICE) return super.getSystemService(name)
                    if (deny) throw SecurityException("Not allowed")
                    return null
                }
            }
            assertFalse(CaptureClipboard.copySelection(restricted, image, "Table", "data", false))
            assertEquals("Could not copy this selection. Try again.", ShadowToast.getTextOfLatestToast().toString())
            CaptureClipboard.copyCode(restricted, "Phone", "123", "Copied")
            assertEquals("Could not copy this item. Try again.", ShadowToast.getTextOfLatestToast().toString())
        }
        assertFalse(CaptureClipboard.copySelection(app, image, "Text", "", false))
        image.recycle()
        assertFalse(CaptureClipboard.copySelection(app, image, "Text", "gone", true))
        assertEquals("keep", value())
        assertNull(BitmapRepository.captureRegion(image))
    }

    @Test fun replyAndAssistantTranslationCopiesHonorTheActualChatAndPreserveFormatting() {
        ScreenImageSavePreferences.setCopyTextAutomatic(app, true)
        val text = "Item\t00123\r\n  e\u0301 🇫🇷"
        CaptureClipboard.copyReply(app, text, ghost = true)
        assertEquals(text, value())
        assertEquals("Reply copied", ShadowToast.getTextOfLatestToast().toString())
        assertTrue(sensitive())
        CaptureClipboard.copyReply(app, text, ghost = false)
        assertEquals(text, value())
        assertFalse(sensitive())
        assertTrue(CaptureClipboard.write(app, "On-device translation", text, true))
        assertTrue(sensitive())
        assertEquals(text, value())
        assertNull(BitmapRepository.captureRegion(image))
    }

    @Test fun replyNeverClaimsSuccessIfTheServiceIsMissingOrBlocked() {
        for (deny in listOf(false, true)) {
            val restricted = object : ContextWrapper(app) {
                override fun getSystemService(name: String): Any? {
                    if (name != Context.CLIPBOARD_SERVICE) return super.getSystemService(name)
                    if (deny) throw SecurityException("blocked")
                    return null
                }
            }
            CaptureClipboard.copyReply(restricted, "new", true)
            assertEquals("Could not copy this reply. Try again.", ShadowToast.getTextOfLatestToast().toString())
            assertFalse(CaptureClipboard.write(restricted, "On-device translation", "new", false))
            assertEquals("keep", value())
        }
    }

    @Test fun explicitCodeCopiesAlwaysHidePreviewAndDoNotAuthorizeSnapshotSaving() {
        ScreenImageSavePreferences.setCopyTextAutomatic(app, true)
        CaptureClipboard.copyCode(app, "WiFi Password", "  synthetic secret  ", "Copied")
        assertEquals("  synthetic secret  ", value())
        assertTrue(sensitive())
        assertNull(BitmapRepository.captureRegion(image))
    }

    @Test fun openingSmartHitsDoesNotCopyOrChangeTheRequestedAction() {
        val requests = mutableListOf<Intent>()
        val host = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) { requests.add(intent) }
        }
        for (hit in listOf(SmartHit("web", "https://example.org/"),
            SmartHit("mail", "mailto:hello@example.org", Intent.ACTION_SENDTO),
            SmartHit("phone", "tel:+12025550123", Intent.ACTION_DIAL),
            SmartHit("handle", "upi://pay?pa=name%40bank"))) {
            assertTrue(QrActions.openSmartHit(host, hit))
            assertEquals(hit.uri, requests.last().dataString)
            assertEquals(hit.action, requests.last().action)
            assertNotEquals(0, requests.last().flags and Intent.FLAG_ACTIVITY_NEW_TASK)
            assertEquals("keep", value())
        }
        assertFalse(QrActions.openSmartHit(host, SmartHit("phone", "tel:+12025550123", Intent.ACTION_CALL)))
        assertFalse(QrActions.openSmartHit(host, SmartHit("bad", "file:///private")))
        assertNull(QrActions.createIntent("mailto:hello@example.org"))
        assertEquals(4, requests.size)
    }

    @Test fun absentHandlersNeverAlterClipboardOrSaveContactsDirectly() {
        val blocked = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) { throw SecurityException("blocked") }
        }
        val contact = QrResult.VCard("Example", "+12025550123", "hello@example.org", "dummy")
        assertFalse(QrActions.openSmartHit(blocked, SmartHit("web", "https://example.org/")))
        assertFalse(QrActions.openContact(blocked, contact))
        var request: Intent? = null
        val host = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) { request = intent }
        }
        assertTrue(QrActions.openContact(host, contact))
        assertEquals(Intent.ACTION_INSERT, request?.action)
        assertEquals(contact.email, request?.getStringExtra(ContactsContract.Intents.Insert.EMAIL))
        assertEquals("keep", value())
    }
}
