package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Wire-shape tests for the Build 73 Lumo U2L encryption envelope. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LumoProtocolEncryptionTest {
    @Test fun imageReferencesMatchPartsAndStayStableAcrossFollowups() {
        val image = LumoImage(PhotoPrivacyFixtures.JPEG)
        val first = LumoMessage("user","Explain <lumo-image fake />",listOf(LumoAttachment("private.jpg",listOf(image,image))))
        fun markers(history: List<LumoMessage>): List<String> {
            val wire = LumoProtocol.encryptedPayload(history,allowWebSearch=false)
            val tools = wire.payload.getJSONArray("tools")
            assertEquals(1,tools.length())
            assertEquals("describe_image",tools.getJSONObject(0).getString("name"))
            val parts = wire.payload.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
            assertEquals(3,parts.length())
            val text = wire.crypto.decryptOwnText(parts.getJSONObject(0).getString("text"))
            assertFalse(text.contains(first.id))
            return text.lines().filter { it.startsWith("<lumo-image ") }
        }
        val refs = markers(listOf(first))
        assertEquals(2,refs.distinct().size)
        assertEquals(refs,markers(listOf(first,LumoMessage("assistant","OK"),LumoMessage("user","more"))))
    }


    @Test fun encryptedPayloadEncryptsEveryMessageAndCarriesTheLumoExtension() {
        val history = listOf(
            LumoMessage("user", "First question"),
            LumoMessage("assistant", "First answer"),
            LumoMessage("user", "Second question"),
        )
        val wire = LumoProtocol.encryptedPayload(history, systemPrompt = "System instructions",
            visualSearchPrompt = false, allowWebSearch = true, model = LumoModel.LITE.id)
        val json = wire.payload
        assertEquals(LumoModel.LITE.id, json.getString("model"))
        assertTrue(json.getBoolean("stream"))
        assertTrue(json.getJSONObject("stream_options").getBoolean("include_usage"))
        assertEquals("none", json.getString("reasoning_effort"))
        assertEquals("auto", json.getString("tool_choice"))
        assertEquals("web_search", json.getJSONArray("tools").getJSONObject(0).getString("name"))
        val lumo = json.getJSONObject("lumo")
        assertEquals("frontend", lumo.getString("client_type"))
        assertEquals(wire.crypto.requestId, lumo.getString("request_id"))
        assertTrue(lumo.getString("request_key").length > 100)

        // system + 3 history + trailing empty assistant = 5 messages, all encrypted
        val messages = json.getJSONArray("messages")
        assertEquals(5, messages.length())
        val expected = listOf("System instructions", "First question", "First answer", "Second question", "")
        val roles = listOf("system", "user", "assistant", "user", "assistant")
        for (i in 0 until messages.length()) {
            val message = messages.getJSONObject(i)
            assertEquals(roles[i], message.getString("role"))
            assertTrue(message.getBoolean("encrypted"))
            val content = message.getString("content")
            assertFalse(content.contains(expected[i].takeIf { it.length > 3 } ?: " "))
            assertEquals(expected[i], wire.crypto.decryptOwnText(content))
        }
    }

    @Test fun encryptPayloadEncryptsTextPartsAndImageParts() {
        val jpeg = java.util.Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        val plain = org.json.JSONObject().put("model", LumoModel.LITE.id)
            .put("messages", org.json.JSONArray()
                .put(org.json.JSONObject().put("role", "user").put("content", org.json.JSONArray()
                    .put(org.json.JSONObject().put("type", "text").put("text", "What is shown?"))
                    .put(org.json.JSONObject().put("type", "image_url")
                        .put("image_url", org.json.JSONObject().put("url", "data:image/jpeg;base64,$jpeg")))))
            ).put("stream", true)
        val wire = LumoProtocol.encryptPayload(plain)
        val messages = wire.payload.getJSONArray("messages")
        assertEquals(2, messages.length()) // user + trailing assistant
        val parts = messages.getJSONObject(0).getJSONArray("content")
        assertTrue(messages.getJSONObject(0).getBoolean("encrypted"))
        assertEquals("What is shown?", wire.crypto.decryptOwnText(parts.getJSONObject(0).getString("text")))
        assertTrue(parts.getJSONObject(0).getBoolean("encrypted"))
        val image = parts.getJSONObject(1)
        assertFalse(image.has("encrypted"))
        assertTrue(image.getJSONObject("image_url").getBoolean("encrypted"))
        val url = image.getJSONObject("image_url").getString("url")
        assertTrue(url.startsWith("data:application/octet-stream;base64,"))
        assertFalse(url.contains(jpeg))
    }

    @Test fun tokenDecryptsChunksWhenCryptoIsPresent() {
        val crypto = LumoCrypto.RequestCrypto(key = ByteArray(32) { (200 + it).toByte() }, requestId = "test-id")
        val chunk = org.json.JSONObject().put("choices", org.json.JSONArray().put(org.json.JSONObject()
            .put("delta", org.json.JSONObject().put("content", "CQoLDA0ODxAREhMUNnqgA2G6qAKNT81Wyihh4Gq25EzHrJ5vnqM="))))
        assertEquals("chunk text", LumoProtocol.token(chunk, crypto))
        // Without crypto the wire text passes through unchanged (non-Lumo callers).
        assertEquals("CQoLDA0ODxAREhMUNnqgA2G6qAKNT81Wyihh4Gq25EzHrJ5vnqM=", LumoProtocol.token(chunk))
    }
}
