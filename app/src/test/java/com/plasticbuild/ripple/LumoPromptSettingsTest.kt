package com.plasticbuild.ripple

import android.content.Context
import android.os.Parcelable
import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LumoPromptSettingsTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    @Before fun clearPrompt() { LumoPromptSettings.reset(app) }

    @Test fun savedUnicodeAndNewlinesSurviveAFreshContext() {
        val prompt = "Türkçe yanıtla.\n\n日本語も読んでください.\nKeep this spacing:  one   two."
        assertEquals(LumoPromptSettings.DEFAULT_PROMPT, LumoPromptSettings.get(app))
        assertTrue(LumoPromptSettings.save(app, prompt))
        val freshContext = app.createPackageContext(app.packageName, 0)
        assertEquals(prompt, LumoPromptSettings.get(freshContext))
    }

    @Test fun invalidEditsDoNotOverwriteSavedInstructions() {
        assertTrue(LumoPromptSettings.save(app, "Answer briefly."))
        assertFalse(LumoPromptSettings.save(app, " \n\t"))
        assertFalse(LumoPromptSettings.save(app, "x".repeat(LumoPromptSettings.MAX_LENGTH + 1)))
        assertEquals("Answer briefly.", LumoPromptSettings.get(app))
    }

    @Test fun restoreDefaultRemovesTheOverride() {
        LumoPromptSettings.save(app, "Custom instructions")
        LumoPromptSettings.reset(app)
        assertEquals(LumoPromptSettings.DEFAULT_PROMPT, LumoPromptSettings.get(app))
        assertFalse(app.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).contains("lumo_prompt"))
        LumoPromptSettings.save(app, LumoPromptSettings.DEFAULT_PROMPT)
        assertFalse(app.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).contains("lumo_prompt"))
    }

    @Test fun editedSystemPromptKeepsOriginalPhotoAndFollowUp() {
        val initial = LumoMessage("user", LumoConversation.INITIAL_IMAGE_PROMPT,
            listOf(LumoAttachment("Screen selection", listOf(LumoImage(PhotoPrivacyFixtures.JPEG)))), null)
        val history = listOf(initial, LumoMessage("assistant", "A flower"), LumoMessage("user", "What kind?"))
        val custom = "Answer in Turkish. Use two sentences."
        LumoPromptSettings.save(app, custom)
        val messages = LumoProtocol.payload(history, systemPrompt = LumoPromptSettings.get(app)).getJSONArray("messages")
        assertEquals(LumoPromptSettings.forRequest(custom), messages.getJSONObject(0).getString("content"))
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals("data:image/jpeg;base64,${PhotoPrivacyFixtures.JPEG}", messages.getJSONObject(1).getJSONArray("content")
            .getJSONObject(1).getJSONObject("image_url").getString("url"))
        assertEquals("What kind?", messages.getJSONObject(3).getString("content"))
        LumoPromptSettings.save(app, "Now answer in English.")
        val next = LumoProtocol.payload(history, systemPrompt = LumoPromptSettings.get(app))
        assertEquals(LumoPromptSettings.forRequest("Now answer in English."), next.getJSONArray("messages").getJSONObject(0).getString("content"))
    }

    @Test fun upgradeReinforcesSavedPhotoPromptWithoutOverwritingItOrChangingAttachments() {
        val oldCustom="Identify the selected product and give reliable sources."
        LumoPromptSettings.save(app,oldCustom)
        val photo=LumoMessage("user",LumoConversation.INITIAL_IMAGE_PROMPT,
            listOf(LumoAttachment("original-photo.jpg",listOf(LumoImage(PhotoPrivacyFixtures.JPEG)))),null)
        val messages=LumoProtocol.payload(listOf(photo),systemPrompt=LumoPromptSettings.get(app)).getJSONArray("messages")
        val system=messages.getJSONObject(0).getString("content")
        assertTrue(system.startsWith(oldCustom+"\n\n"));assertTrue(system.endsWith(LumoPromptSettings.PHOTO_FOCUS))
        assertEquals(oldCustom,LumoPromptSettings.get(app))
        val content=messages.getJSONObject(1).getJSONArray("content")
        assertEquals("data:image/jpeg;base64,${PhotoPrivacyFixtures.JPEG}",content.getJSONObject(1).getJSONObject("image_url").getString("url"))
        assertFalse(content.toString().contains("original-photo.jpg"))
        assertTrue(content.getJSONObject(0).getString("text").contains("not the uploaded file"))
    }

    @Test fun currentDefaultPhotoGuidanceIsSentOnlyOnce() {
        val system=LumoProtocol.payload(emptyList()).getJSONArray("messages").getJSONObject(0).getString("content")
        assertEquals(LumoPromptSettings.DEFAULT_PROMPT,system)
        assertEquals(system.indexOf(LumoPromptSettings.PHOTO_FOCUS),system.lastIndexOf(LumoPromptSettings.PHOTO_FOCUS))
        assertTrue(system.contains("Only discuss file properties if the user's own typed question specifically requests them."))
    }

    @Test fun gearEditorSavesResetsAndRejectsAnEmptyDraft() {
        val settings = SettingsAccess(app, true)
        settings.bind(true, true, {}, {})
        val panel = descendants(settings).filterIsInstance<LumoPromptView>().single()
        val views = descendants(panel)
        val editor = views.filterIsInstance<EditText>().single()
        val save = views.filterIsInstance<Button>().single { it.text == "Save" }
        assertEquals(LumoPromptSettings.DEFAULT_PROMPT, editor.text.toString())
        editor.setText("Give me a concise identification.\nInclude reliable sources.")
        assertTrue(save.performClick())
        assertEquals(editor.text.toString(), LumoPromptSettings.get(app))
        editor.setText(" ")
        assertFalse(save.isEnabled)
        views.filterIsInstance<Button>().single { it.text == "Restore default" }.performClick()
        assertEquals(LumoPromptSettings.DEFAULT_PROMPT, editor.text.toString())
        assertEquals(LumoPromptSettings.DEFAULT_PROMPT, LumoPromptSettings.get(app))
        val home = SettingsAccess(app, false)
        home.bind(true, true, {}, {})
        assertFalse(descendants(home).any { it is LumoPromptView })
    }

    @Test fun rotationRestoresExpandedUnsavedDraftWithoutSavingIt() {
        val panel = LumoPromptView(app)
        val views = descendants(panel)
        views.filterIsInstance<Button>().single { it.text == "Lumo prompt ▾" }.performClick()
        views.filterIsInstance<EditText>().single().setText("An unfinished draft")
        val state = SparseArray<Parcelable>()
        panel.saveHierarchyState(state)
        val replacement = LumoPromptView(app)
        replacement.restoreHierarchyState(state)
        assertEquals("An unfinished draft", descendants(replacement).filterIsInstance<EditText>().single().text.toString())
        assertTrue(descendants(replacement).filterIsInstance<Button>().any { it.text == "Lumo prompt ▴" })
        assertEquals(LumoPromptSettings.DEFAULT_PROMPT, LumoPromptSettings.get(app))
    }

    @Test fun googleDefaultKeepsVisualGuidanceWithoutLumoIdentityOrGreeting() {
        val prompt = LumoPromptSettings.forGoogleRequest(LumoPromptSettings.get(app))
        assertFalse(prompt.contains("You are Lumo"))
        assertFalse(prompt.contains("without claiming to be Google"))
        assertTrue(prompt.contains("without a greeting or introduction"))
        assertTrue(prompt.endsWith(LumoPromptSettings.DEFAULT_PROMPT.substringAfter("\n\n")))
        assertEquals(prompt.indexOf(LumoPromptSettings.PHOTO_FOCUS), prompt.lastIndexOf(LumoPromptSettings.PHOTO_FOCUS))
        assertEquals(LumoPromptSettings.DEFAULT_PROMPT, LumoPromptSettings.get(app))
    }

    @Test fun googleRecognizesExactSavedReleaseDefaultWithoutRewritingPreferences() {
        app.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit()
            .putString("lumo_prompt", LumoPromptSettings.DEFAULT_PROMPT).commit()
        assertFalse(LumoPromptSettings.forGoogleRequest(LumoPromptSettings.get(app)).contains("You are Lumo"))
        assertEquals(LumoPromptSettings.DEFAULT_PROMPT,
            app.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).getString("lumo_prompt", null))
    }

    @Test fun googleKeepsExactExplicitCustomPromptIncludingChosenIdentity() {
        val custom = "You are Lumo in my story.\nTürkçe yanıtla. Preserve  this spacing."
        assertTrue(LumoPromptSettings.save(app, custom))
        assertEquals(LumoPromptSettings.forRequest(custom), LumoPromptSettings.forGoogleRequest(LumoPromptSettings.get(app)))
        assertEquals(custom, LumoPromptSettings.get(app))
        assertEquals(LumoPromptSettings.forRequest(custom), LumoPromptSettings.forGoogleRequest(LumoPromptSettings.forRequest(custom)))
    }

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
