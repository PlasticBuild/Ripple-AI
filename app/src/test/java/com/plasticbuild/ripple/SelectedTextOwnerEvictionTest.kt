package com.plasticbuild.ripple

import android.os.Looper
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** The actual bounded registry and selected-text factories; never starts inference or a browser. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
class SelectedTextOwnerEvictionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val sessions = mutableListOf<SelectedTextSearchSession>()
    private val selected = "Exact selected words & 中文\nsecond line"
    private val context = "SECONDARY CONTEXT: synthetic coffee advertisement"

    @Before fun setup() {
        LumoSupport.endSession()
        app.getSharedPreferences("circle_custom", 0).edit().clear().putBoolean("chat_history_saving", false).commit()
        app.getSharedPreferences("ui_prefs", 0).edit().clear().commit()
        EngineSupport.NAMES.forEach { EngineSupport.setEnabled(app, it, true) }
        SearchPreloadSettings.setEnabled(app, true)
    }
    @After fun cleanup() {
        sessions.forEach(SelectedTextSearchSession::close)
        LumoSupport.endSession(); shadowOf(Looper.getMainLooper()).idle()
    }
    private fun registrySize(): Int = ReflectionHelpers.getField<Map<String, *>>(LumoSupport, "sessions").size
    private fun assertOwner(url: String, engine: String, ghost: Boolean, manualOnline: Boolean) {
        val owner = requireNotNull(LumoSupport.conversation(url))
        assertEquals(when (engine) { "Local AI" -> ChatProvider.LOCAL; "Brave AI" -> ChatProvider.BRAVE; "Duck.ai" -> ChatProvider.DUCK; else -> ChatProvider.LUMO }, owner.provider)
        assertEquals(ghost, owner.ghost); assertEquals(manualOnline, owner.manualOnline)
        assertEquals(selected, ReflectionHelpers.getField<String>(owner, "selection"))
        assertTrue(ReflectionHelpers.getField<Boolean>(owner, "selectedTextSearch"))
        assertEquals("Only the local owner may use surrounding OCR after recreation", engine == "Local AI", owner.systemPrompt().contains(context))
        assertTrue(owner.messages.isEmpty()); assertTrue(owner.stagedAttachments.isEmpty()); assertEquals(0, owner.submitted)
        assertTrue("The registry must stay bounded", registrySize() <= 3)
    }

    @Test fun allNativeRoutesRecreateTheirExactSelectionAfterActualThreeOwnerEviction() {
        ChatRoutingSettings.setLocalOnly(app, true)
        val session = SelectedTextSearchSession(selected, context).also(sessions::add)
        session.prepareEnabled(app)
        val native = listOf("Local AI", "Brave AI", "Lumo", "Duck.ai")
        val first = native.associateWith { requireNotNull(session.prepare(app, it)) }
        assertEquals(3, registrySize())
        repeat(3) { LumoSupport.prepareLocalDraft(app); assertTrue(registrySize() <= 3) }
        first.values.forEach { assertNull("Actual cap eviction must retire the old owner", LumoSupport.conversation(it)) }
        native.forEach { engine ->
            val replacement = requireNotNull(session.prepare(app, engine))
            assertNotEquals(first[engine], replacement)
            assertEquals(replacement, session.prepare(app, engine))
            assertOwner(replacement, engine, ghost = false, manualOnline = engine != "Local AI")
            if (engine != "Local AI") {
                val owner = requireNotNull(LumoSupport.conversation(replacement))
                owner.start()
                assertEquals(selected, owner.draft); assertTrue(owner.messages.isEmpty()); assertFalse(owner.busy)
            }
        }
    }

    @Test fun normalPreparationRemainsUnsentUntilItsNativeViewStartsTheChosenOwner() {
        ChatRoutingSettings.setLocalOnly(app, false)
        val session = SelectedTextSearchSession(selected, context).also(sessions::add)
        val old = requireNotNull(session.prepare(app, "Brave AI"))
        repeat(3) { LumoSupport.prepareLocalDraft(app) }
        assertNull(LumoSupport.conversation(old))
        val replacement = requireNotNull(session.prepare(app, "Brave AI"))
        assertNotEquals(old, replacement)
        assertOwner(replacement, "Brave AI", ghost = false, manualOnline = false)
        assertFalse(requireNotNull(LumoSupport.conversation(replacement)).busy)
    }

    @Test fun ghostRecreationKeepsItsOwnershipAndDoesNotGrantAnOnlineSend() {
        ChatRoutingSettings.setLocalOnly(app, false)
        val session = SelectedTextSearchSession(selected, context, ghost = true).also(sessions::add)
        val first = listOf("Local AI", "Lumo").associateWith { requireNotNull(session.prepare(app, it)) }
        repeat(3) { LumoSupport.prepareLocalDraft(app, ghost = true) }
        first.forEach { (engine, previous) ->
            assertNull(LumoSupport.conversation(previous))
            val replacement = requireNotNull(session.prepare(app, engine))
            assertNotEquals(previous, replacement)
            assertOwner(replacement, engine, ghost = true, manualOnline = engine == "Lumo")
            if (engine == "Lumo") {
                val owner = requireNotNull(LumoSupport.conversation(replacement))
                owner.start(); assertEquals(selected, owner.draft); assertTrue(owner.messages.isEmpty())
            }
        }
        assertNull(session.prepare(app, "Brave AI")); assertNull(session.prepare(app, "Google")); assertNull(session.prepare(app, "Duck.ai"))
        session.close()
        assertNull(session.prepare(app, "Lumo"))
    }

    @Test fun sharedPendingSavePlaceholderDoesNotMakeAnotherNativeRouteLookLikeAWebsite() {
        ChatRoutingSettings.setLocalOnly(app, true)
        val session = SelectedTextSearchSession(selected, context).also(sessions::add)
        // All native factories can return the same pending-save placeholder.
        // Reproduce that cache state without creating a disk failure or a worker.
        val routes = ReflectionHelpers.getField<MutableMap<String, String>>(session, "routes")
        val owned = ReflectionHelpers.getField<MutableSet<String>>(session, "nativeRoutes")
        listOf("Local AI", "Brave AI", "Lumo").forEach { routes[it] = LumoSupport.PENDING_ARCHIVE_URL }
        owned += LumoSupport.PENDING_ARCHIVE_URL
        listOf("Local AI", "Brave AI", "Lumo").forEach { engine ->
            val replacement = requireNotNull(session.prepare(app, engine))
            assertNotEquals(LumoSupport.PENDING_ARCHIVE_URL, replacement)
            assertOwner(replacement, engine, ghost = false, manualOnline = engine != "Local AI")
        }
    }
}
