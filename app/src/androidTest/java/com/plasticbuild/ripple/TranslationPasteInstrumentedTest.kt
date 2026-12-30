package com.plasticbuild.ripple

import android.os.Build
import android.text.Selection
import android.text.Spannable
import android.view.ContentInfo
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise a real editor's clipboard receive path without reading or replacing the device clipboard. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.S)
class TranslationPasteInstrumentedTest {
    @Test fun compareAndPasteUsesOnlyTheVisibleVersion() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(BuildConfig.DEBUG && instrumentation.targetContext.packageName == "com.plasticbuild.ripple.app.fix85qa")
        assertNull(ScreenProcessing.current())
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var panel: TextTranslation.Panel
            scenario.onActivity { activity ->
                panel = TextTranslation.Panel(activity, "La casa\t42")
                panel.localAnswer = "The house\t42"
                panel.render()
                panel.dialog.show()
                panel.theme()
            }
            try {
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    assertTrue(panel.compareButton.isShown)
                    assertTrue(panel.compareButton.performClick())
                    assertEquals("La casa\t42", panel.result.text.toString())
                    Selection.setSelection(panel.result.text as Spannable, 7, 3)
                    panel.render()
                    assertEquals("casa", panel.searchText())
                    assertTrue(panel.copyButton.performClick())
                    val target = EditText(activity)
                    assertTrue(target.onTextContextMenuItem(android.R.id.paste))
                    assertEquals("casa", target.text.toString())
                    assertTrue(panel.compareButton.performClick())
                    assertEquals("The house\t42", panel.searchText())
                }
            } finally { scenario.onActivity { panel.dialog.dismiss() } }
        }
    }

    @Test fun longTranslationKeepsControlsAndPastesOnlySelectedGraphemes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(BuildConfig.DEBUG && instrumentation.targetContext.packageName in setOf("com.plasticbuild.ripple.app.idleqa", "com.plasticbuild.ripple.app.fix85qa"))
        assertNull(ScreenProcessing.current())
        val selected = "Cafe\u0301\t42\n中文 · مرحبا 👨‍👩‍👧‍👦"
        val answer = "Before $selected after\n" + "Long translated paragraph in a folded window.\n".repeat(80)
        lateinit var panel: TextTranslation.Panel
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                panel = TextTranslation.Panel(activity, "Synthetic text")
                panel.localAnswer = answer
                panel.render()
                panel.dialog.show()
                panel.theme()
            }
            try {
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    assertTrue(panel.scroll.canScrollVertically(1))
                    val actions = listOf(panel.copyButton, panel.searchButton, panel.closeButton)
                    for (action in actions) {
                        val bounds = android.graphics.Rect()
                        assertTrue(action.getGlobalVisibleRect(bounds))
                        assertEquals(action.height, bounds.height())
                        assertTrue(bounds.height() >= (48 * activity.resources.displayMetrics.density).toInt())
                    }
                    val text = panel.result.text as Spannable
                    val start = answer.indexOf(selected)
                    // The reversed selection ends inside the family emoji.
                    Selection.setSelection(text, start + selected.length - 2, start)
                    panel.render()
                    assertEquals(selected, panel.searchText())
                    val clip = TextTranslation.translationClip(panel.searchText(), true)
                    assertTrue(requireNotNull(clip.description.extras).getBoolean("android.content.extra.IS_SENSITIVE"))
                    val target = EditText(activity)
                    target.setText("[]")
                    target.setSelection(1)
                    val content = ContentInfo.Builder(clip, ContentInfo.SOURCE_CLIPBOARD).build()
                    assertNull(target.performReceiveContent(content))
                    assertEquals("[$selected]", target.text.toString())
                    val accent = answer.indexOf('\u0301')
                    Selection.setSelection(text, accent, accent + 1)
                    assertEquals("e\u0301", panel.searchText())
                    Selection.setSelection(text, start, start)
                    assertEquals(answer, panel.searchText())
                }
            } finally {
                scenario.onActivity { panel.dialog.dismiss() }
            }
        }
    }
}
