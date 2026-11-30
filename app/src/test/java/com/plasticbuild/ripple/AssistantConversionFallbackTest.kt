package com.plasticbuild.ripple

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.security.MessageDigest

/** Approval/data bindings are pure; these tests cannot contact the online fallback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantConversionFallbackTest {
    private fun hash(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it.toInt() and 255) }
    private val catalog = JSONObject().put("schema", 1).put("engines", JSONObject().put("videoFallback", JSONArray()
        .put(JSONObject().put("extension", "mp4").put("read", true).put("write", true))
        .put(JSONObject().put("extension", "rm").put("read", true).put("write", false))))
    @Test fun EligibilityUsesClosedReadAndWriteDirections() {
        assertTrue(AssistantConversionFallback.eligible(catalog, "rm", "mp4"))
        assertFalse(AssistantConversionFallback.eligible(catalog, "mp4", "rm"))
        assertFalse(AssistantConversionFallback.eligible(catalog, "pdf", "mp4"))
        assertFalse(AssistantConversionFallback.eligible(catalog, "mp4", "unknown"))
    }
    @Test fun ApprovalBindsServerOriginalNameBytesHashAndTarget() {
        val bytes = "synthetic".toByteArray()
        val consent = AssistantConversionFallback.Consent(name = "synthetic.mp4", bytes = bytes.size, sha256 = hash(bytes), target = "webm")
        assertTrue(AssistantConversionFallback.validGrant(consent, "synthetic.mp4", bytes, "webm"))
        assertFalse(AssistantConversionFallback.validGrant(consent, "other.mp4", bytes, "webm"))
        assertFalse(AssistantConversionFallback.validGrant(consent, "synthetic.mp4", "different".toByteArray(), "webm"))
        assertFalse(AssistantConversionFallback.validGrant(consent, "synthetic.mp4", bytes, "mkv"))
        assertFalse(AssistantConversionFallback.validGrant(consent.copy(server = "https://other.invalid"), "synthetic.mp4", bytes, "webm"))
    }
    @Test fun ReceiptRequiresExactSuccessfulUuidAndSecretShape() {
        fun receipt(id: String = "00000000-0000-0000-0000-000000000000", auth: String = "a".repeat(128)) =
            JSONObject().put("type", "success").put("data", JSONObject().put("id", id).put("auth", auth).put("state", "Processing"))
        assertEquals("00000000-0000-0000-0000-000000000000", AssistantConversionFallback.parseUpload(receipt()).id)
        listOf(receipt(id = "../private"), receipt(auth = "a".repeat(64)), receipt().put("type", "error")).forEach {
            try { AssistantConversionFallback.parseUpload(it); fail("Untrusted receipt accepted") } catch (_: IOException) { }
        }
    }
    @Test fun SupportedOptionsAreFrozenAndMappedWithoutChangingTheirMeaning() {
        val options = JSONObject().put("bitrate", 192).put("sampleRate", 48000).put("channels", 1)
            .put("fps", 24).put("resolution", "1280x720").put("metadata", true)
        val settings = AssistantConversionFallback.settings(JSONObject().put("options", options))!!
        options.put("bitrate", 320).put("metadata", false)
        val remote = settings.json()
        assertEquals("192", remote.getString("audioBitrate"))
        assertEquals("48000", remote.getString("sampleRate"))
        assertEquals("1", remote.getString("audioChannels"))
        assertEquals("24", remote.getString("fps"))
        assertEquals("1280x720", remote.getString("resolution"))
        assertTrue(remote.getBoolean("metadata"))
        assertFalse(remote.has("videoBitrate"))
        val bytes = "synthetic".toByteArray()
        val grant = AssistantConversionFallback.Consent(name = "synthetic.mp4", bytes = bytes.size,
            sha256 = hash(bytes), target = "webm", settings = settings)
        assertTrue(AssistantConversionFallback.validGrant(grant, "synthetic.mp4", bytes, "webm", settings))
        assertFalse(AssistantConversionFallback.validGrant(grant, "synthetic.mp4", bytes, "webm", settings.copy(fps = 30)))
    }
    @Test fun UnrepresentableOrInvalidOptionsDoNotOfferFallback() {
        listOf(JSONObject().put("quality", 80), JSONObject().put("imageSequence", false),
            JSONObject().put("other", true), JSONObject().put("bitrate", "192"),
            JSONObject().put("fps", 24.5), JSONObject().put("channels", 3),
            JSONObject().put("resolution", "9999x9999"), JSONObject().put("metadata", "true")).forEach {
            assertNull(AssistantConversionFallback.settings(JSONObject().put("options", it)))
        }
        assertNull(AssistantConversionFallback.settings(JSONObject().put("options", "unknown")))
        assertEquals(AssistantConversionFallback.Settings(), AssistantConversionFallback.settings(JSONObject()))
        assertFalse(AssistantConversionFallback.Settings().json().getBoolean("metadata"))
    }
    @Test fun DisabledFallbackAndLocalOnlyDoNotAskForUpload() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        ConversionFallbackSettings.setEnabled(context, false)
        var asked = false
        val plan = AssistantPdfPlan(listOf(AssistantPdfPlan.Step("convert-file", JSONObject().put("target", "webm"))))
        assertNull(AssistantConversionFallback.execute(context, plan, emptyList(), { asked = true; true }, {}))
        ConversionFallbackSettings.setEnabled(context, true)
        val original = ChatRoutingSettings.localOnly(context)
        try {
            ChatRoutingSettings.setLocalOnly(context, true)
            assertNull(AssistantConversionFallback.execute(context, plan, emptyList(), { asked = true; true }, {}))
            assertFalse(asked)
        } finally {
            ChatRoutingSettings.setLocalOnly(context, original)
            ConversionFallbackSettings.setEnabled(context, false)
        }
    }
    @Test fun PdfAndWorkflowFailuresHaveNoSpeculativeOnlineFallback() = runBlocking {
        var asked = false
        val result = AssistantConversionFallback.execute(RuntimeEnvironment.getApplication(),
            AssistantPdfPlan(listOf(AssistantPdfPlan.Step("compress-pdf", JSONObject()))), emptyList(), { asked = true; true }, {})
        assertNull(result); assertFalse(asked)
    }
}
