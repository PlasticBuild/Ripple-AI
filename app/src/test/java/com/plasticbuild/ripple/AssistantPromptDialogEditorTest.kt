package com.plasticbuild.ripple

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
@Config(sdk = [35])
class AssistantPromptDialogEditorTest {
    private val context get() = RuntimeEnvironment.getApplication()
    @Before fun clear() { context.getSharedPreferences("circle_custom", 0).edit().clear().commit() }
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    @Test fun dialogEditorIsImmediatelyOpenButWritingADraftNeverSavesIt() {
        val scope = AssistantPromptContext.GENERAL
        val panel = AssistantPromptView(context, scope, editorOnly = true)
        val views = descendants(panel)
        val editor = views.filterIsInstance<EditText>().single()
        assertEquals(View.VISIBLE, editor.visibility)
        assertEquals(View.VISIBLE, (editor.parent as View).visibility)
        assertFalse(views.filterIsInstance<Button>().any { it.contentDescription?.startsWith("Expand ") == true })
        editor.setText("An unsaved dialog draft")
        assertFalse(AssistantPromptSettings.hasOverride(context, scope))
        assertEquals(AssistantPromptSettings.default(scope), AssistantPromptSettings.get(context, scope))
    }

    @Test fun explicitSaveInDialogStillWritesOnlyTheSelectedTaskLayer() {
        val scope = AssistantPromptContext.VOICE
        val views = descendants(AssistantPromptView(context, scope, editorOnly = true))
        views.filterIsInstance<EditText>().single().setText("Speak briefly and clearly.")
        views.filterIsInstance<Button>().single { it.text == "Save" }.performClick()
        assertEquals("Speak briefly and clearly.", AssistantPromptSettings.get(context, scope))
        assertFalse(AssistantPromptSettings.hasOverride(context, AssistantPromptContext.GENERAL))
        assertFalse(AssistantPromptSettings.hasOverride(context, AssistantPromptContext.CHAT))
    }
}
