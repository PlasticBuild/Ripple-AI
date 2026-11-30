package com.plasticbuild.ripple

import android.graphics.Rect as AndroidRect
import android.widget.EditText
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.focusable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.viewinterop.AndroidView

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/** Real native chrome and layout, with a synthetic content slot rather than an unopened GeckoView. */
@RunWith(AndroidJUnit4::class)
class InlineDocumentLayoutInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun editorUsesTranscriptWidthAndReflowsTheSameContentSlot() {
        val width = mutableIntStateOf(360)
        val height = mutableIntStateOf(520)
        val entered = AtomicInteger()
        val disposed = AtomicInteger()
        val canceled = AtomicInteger()
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalInterfaceAnimations provides false) {
                MaterialTheme {
                    Box(Modifier.requiredSize(width.intValue.dp, height.intValue.dp).testTag("fixture")) {
                        InlineDocumentEditorLayout("Sign PDF", MaterialTheme.colorScheme.onSurface,
                            height.intValue.dp, { canceled.incrementAndGet() }) {
                            DisposableEffect(Unit) { entered.incrementAndGet(); onDispose { disposed.incrementAndGet() } }
                            Box(Modifier.fillMaxSize().background(Color.White).testTag("synthetic-page"))
                        }
                    }
                }
            }
        }
        fun checkBounds() {
            val root = compose.onNodeWithTag("fixture").fetchSemanticsNode().boundsInRoot
            val editor = compose.onNodeWithTag("chat-document-editor").fetchSemanticsNode().boundsInRoot
            val page = compose.onNodeWithTag("synthetic-page").fetchSemanticsNode().boundsInRoot
            val cancel = compose.onNodeWithTag("chat-document-cancel").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals(root, editor)
            assertEquals(editor.left, page.left, 1f)
            assertEquals(editor.right, page.right, 1f)
            assertEquals(editor.bottom, page.bottom, 1f)
            assertTrue(page.height >= 240f)
            assertTrue(cancel.right <= editor.right + 1f && cancel.bottom <= page.top)
        }
        checkBounds()
        compose.runOnIdle { width.intValue = 300; height.intValue = 400 }
        checkBounds()
        assertEquals(1, entered.get())
        assertEquals(0, disposed.get())
        compose.onNodeWithTag("chat-document-cancel").performClick()
        assertEquals(1, canceled.get())
    }

    @Test fun compactEditorKeepsLargeTextAndCancelAboveItsPage() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f), LocalInterfaceAnimations provides false) {
                MaterialTheme {
                    Box(Modifier.requiredSize(320.dp, 360.dp).testTag("fixture")) {
                        InlineDocumentEditorLayout("Organize & Duplicate PDF", MaterialTheme.colorScheme.onSurface,
                            360.dp, {}) { Box(Modifier.fillMaxSize().testTag("synthetic-page")) }
                    }
                }
            }
        }
        val editor = compose.onNodeWithTag("chat-document-editor").fetchSemanticsNode().boundsInRoot
        val title = compose.onNodeWithText("Organize & Duplicate PDF").assertIsDisplayed().fetchSemanticsNode()
        val cancel = compose.onNodeWithTag("chat-document-cancel").assertIsDisplayed().fetchSemanticsNode()
        val page = compose.onNodeWithTag("synthetic-page").fetchSemanticsNode().boundsInRoot
        for (node in listOf(title, cancel)) {
            assertTrue(node.boundsInRoot.left >= editor.left && node.boundsInRoot.right <= editor.right + 1f)
            assertTrue("Native controls must not be clipped", node.boundsInRoot.height >= node.size.height - 1f)
            assertTrue(node.boundsInRoot.bottom <= page.top)
        }
        assertTrue("Compact mode must retain a usable page viewport", page.height >= 48f)
    }

    @Test fun visibleNativeEditorConsumesRectangleRelocationAfterTheControlReproducesIt() {
        val guarded = mutableStateOf(false)
        val fixture = nativeRectangleFixture(guarded)
        fun headerTop() = compose.onNodeWithTag("relocation-header").fetchSemanticsNode().boundsInRoot.top
        val before = headerTop()
        // This reproduces the native-to-Compose rectangle bridge, rather than assuming that focus
        // alone scrolls. The native view is focused before the request in both halves.
        compose.runOnIdle {
            assertTrue(fixture.view.hasFocus())
            fixture.view.requestRectangleOnScreen(AndroidRect(0, -160, 20, -140), true)
        }
        compose.waitForIdle()
        assertTrue("The unguarded control must reproduce transcript movement", headerTop() > before + 30f)
        compose.runOnIdle {
            guarded.value = true
            fixture.list.requestScrollToItem(0, 230)
        }
        compose.waitForIdle()
        val guardedTop = headerTop()
        val originalView = fixture.view
        compose.runOnIdle {
            assertTrue(fixture.view.hasFocus())
            fixture.view.requestRectangleOnScreen(AndroidRect(0, -160, 20, -140), true)
        }
        compose.waitForIdle()
        assertEquals(guardedTop, headerTop(), 1f)
        compose.runOnIdle {
            assertSame(originalView, fixture.view)
            assertTrue(fixture.view.hasFocus())
            assertEquals("Synthetic editor", fixture.view.text.toString())
        }
        assertEquals(1, fixture.created.get())
    }

    @Test fun clippedNativeEditorStillRevealsItsViewportAfterTranscriptResize() {
        val height = mutableIntStateOf(360)
        val fixture = nativeRectangleFixture(mutableStateOf(true), height)
        val originalView = fixture.view
        compose.runOnIdle { height.intValue = 220 }
        compose.waitForIdle()
        // Let normal focus/resize handling settle, then exercise the explicitly clipped reading position.
        compose.runOnIdle { fixture.list.requestScrollToItem(0, 230) }
        compose.waitForIdle()
        val clipped = compose.onNodeWithTag("native-viewport").fetchSemanticsNode()
        assertTrue("The smaller transcript must actually clip the native editor", clipped.boundsInRoot.height < clipped.size.height - 20f)
        compose.runOnIdle {
            assertTrue(fixture.view.hasFocus())
            fixture.view.requestRectangleOnScreen(AndroidRect(0, 120, 20, 140), true)
        }
        compose.waitForIdle()
        val revealed = compose.onNodeWithTag("native-viewport").fetchSemanticsNode()
        assertTrue("Parent relocation must still reveal a clipped editor", revealed.boundsInRoot.height >= revealed.size.height - 1f)
        compose.runOnIdle {
            assertSame(originalView, fixture.view)
            assertTrue(fixture.view.hasFocus())
            assertEquals("Synthetic editor", fixture.view.text.toString())
            assertTrue("The transcript remains manually scrollable", fixture.list.canScrollBackward)
        }
        assertEquals(1, fixture.created.get())
    }

    @Test fun nativeTouchTransfersFocusAndAcceptsInputWithoutMovingVisibleTranscript() {
        val fixture = nativeRectangleFixture(mutableStateOf(true), startFocused = false)
        val headerBefore = compose.onNodeWithTag("relocation-header").fetchSemanticsNode().boundsInRoot
        val nativeBefore = compose.onNodeWithTag("native-viewport").fetchSemanticsNode()
        assertEquals(nativeBefore.size.height.toFloat(), nativeBefore.boundsInRoot.height, 1f)
        val originalView = fixture.view
        val firstItem = fixture.list.firstVisibleItemIndex
        val firstOffset = fixture.list.firstVisibleItemScrollOffset
        compose.runOnIdle { assertFalse("The native field must begin unfocused", fixture.view.hasFocus()) }

        // Normal pointer dispatch crosses AndroidView's interop bridge. No requestFocus or
        // synthetic rectangle call substitutes for the initial native touch transition.
        compose.onNodeWithTag("native-viewport").performTouchInput { click(center) }
        compose.waitForIdle()
        compose.runOnIdle {
            assertSame(originalView, fixture.view)
            assertTrue("Native touch must transfer focus", fixture.view.isFocused)
            assertTrue("The native field remains a text editor", fixture.view.onCheckIsTextEditor())
            val connection = fixture.view.onCreateInputConnection(EditorInfo())
            assertNotNull("Focus must retain a usable native input connection", connection)
            fixture.view.setSelection(fixture.view.length())
            assertTrue(connection!!.commitText(" INPUT", 1))
            assertEquals("Synthetic editor INPUT", fixture.view.text.toString())
            assertEquals(fixture.view.length(), fixture.view.selectionStart)
            assertEquals(fixture.view.length(), fixture.view.selectionEnd)
            connection.closeConnection()
        }
        compose.waitForIdle()
        val headerAfter = compose.onNodeWithTag("relocation-header").fetchSemanticsNode().boundsInRoot
        assertEquals(headerBefore.left, headerAfter.left, 1f)
        assertEquals(headerBefore.top, headerAfter.top, 1f)
        assertEquals(headerBefore.right, headerAfter.right, 1f)
        assertEquals(headerBefore.bottom, headerAfter.bottom, 1f)
        assertEquals(firstItem, fixture.list.firstVisibleItemIndex)
        assertEquals(firstOffset, fixture.list.firstVisibleItemScrollOffset)
        compose.runOnIdle {
            assertSame(originalView, fixture.view)
            assertTrue(fixture.view.isFocused)
        }
        assertEquals(1, fixture.created.get())
    }

    private class NativeRectangleFixture {
        lateinit var view: EditText
        lateinit var list: LazyListState
        val created = AtomicInteger()
    }

    private fun nativeRectangleFixture(guarded: MutableState<Boolean>,
        viewportHeight: MutableIntState = mutableIntStateOf(360),
        startFocused: Boolean = true): NativeRectangleFixture {
        val fixture = NativeRectangleFixture()
        val initialFocus = FocusRequester()
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalInterfaceAnimations provides false) {
                MaterialTheme {
                    val list = rememberLazyListState(initialFirstVisibleItemIndex = 0,
                        initialFirstVisibleItemScrollOffset = 230)
                    SideEffect { fixture.list = list }
                    Box(Modifier.requiredSize(320.dp, viewportHeight.intValue.dp)
                        .then(if (!startFocused) Modifier.focusRequester(initialFocus).focusable() else Modifier)) {
                    LazyColumn(Modifier.fillMaxSize().testTag("relocation-transcript"), state = list) {
                        item { Spacer(Modifier.height(300.dp)) }
                        item {
                            Column {
                                Box(Modifier.fillMaxWidth().height(40.dp).testTag("relocation-header"))
                                AndroidView(factory = { context ->
                                    EditText(context).apply {
                                        fixture.created.incrementAndGet()
                                        fixture.view = this
                                        setSingleLine()
                                        setText("Synthetic editor")
                                        isFocusableInTouchMode = true
                                    }
                                }, modifier = Modifier.fillMaxWidth().height(180.dp).testTag("native-viewport")
                                    .then(if (guarded.value) Modifier.inlineDocumentViewportBoundary() else Modifier))
                            }
                        }
                        item { Spacer(Modifier.height(600.dp)) }
                    }
                    }
                }
            }
        }
        compose.runOnIdle {
            if (startFocused) assertTrue(fixture.view.requestFocus())
            else assertTrue(initialFocus.requestFocus(FocusDirection.Enter))
        }
        compose.waitForIdle()
        compose.runOnIdle { fixture.list.requestScrollToItem(0, 230) }
        compose.waitForIdle()
        return fixture
    }
}
