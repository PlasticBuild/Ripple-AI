package com.plasticbuild.ripple

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import androidx.activity.ComponentActivity
import com.plasticbuild.ripple.data.BitmapRepository
import com.plasticbuild.ripple.ui.components.CopyTextOverlayManager
import com.plasticbuild.ripple.ui.components.TextNode
import com.plasticbuild.ripple.ui.components.Word
import com.plasticbuild.ripple.formula.FormulaCancellation
import com.plasticbuild.ripple.formula.FormulaFailure
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/** Real overlay/Copy button/clipboard; only the frozen OCR producer is replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class CaptureAutomaticCopyIntegrationTest {
    class Host : ComponentActivity()
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var host: ActivityController<Host>
    private lateinit var manager: CopyTextOverlayManager
    private lateinit var image: Bitmap
    private lateinit var result: CompletableDeferred<CaptureTextRead>
    private val readScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val unexpectedReads = AtomicInteger()
    private val clipboard get() = app.getSystemService(ClipboardManager::class.java)
    private val tableArea = Rect(60, 60, 650, 310)
    private val tsv = "Item\tQty\tColor\r\nApple\t2\tRed\r\nPear\t\tGreen\r\nPlum\t2\tBlue"

    @Before fun setup() {
        CaptureWorkLifecycle.resetForTest(); ExternalActivityGuard.resetForTest()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        image = Bitmap.createBitmap(1000, 500, Bitmap.Config.ARGB_8888)
        BitmapRepository.setScreenshot(image, app)
        host = Robolectric.buildActivity(Host::class.java).create().start().resume()
        manager = CopyTextOverlayManager(host.get(), image, localOnly = true, passivePreparation = false)
        result = CompletableDeferred()
        val scan = CaptureTextScan<CaptureTextRead>(readScope) {
            unexpectedReads.incrementAndGet()
            error("A second OCR pass must not run")
        }
        ReflectionHelpers.setField(scan, "pending", result)
        ReflectionHelpers.setField(manager, "recognition", scan)
        clipboard.setPrimaryClip(ClipData.newPlainText("before", "KEEP"))
    }

    @After fun cleanup() {
        manager.release()
        host.pause().stop().destroy()
        readScope.cancel(); BitmapRepository.clear()
        image.recycle()
        CaptureWorkLifecycle.resetForTest(); ExternalActivityGuard.resetForTest()
    }

    private fun words(): List<Word> {
        val rows = listOf(listOf("Item", "Qty", "Color"), listOf("Apple", "2", "Red"),
            listOf("Pear", "", "Green"), listOf("Plum", "2", "Blue"))
        val values = rows.flatMapIndexed { row, cells -> cells.mapIndexedNotNull { column, value ->
            value.takeIf { it.isNotEmpty() }?.let {
                Word(it, 0, 0, it.length, RectF(100f + column * 200f, 90f + row * 50f,
                    190f + column * 200f, 110f + row * 50f), .95f)
            }
        } }.toMutableList()
        // Deliberately interleaved: selecting first..last would incorrectly include this word.
        values.add(4, Word("OUTSIDE", 0, 0, 7, RectF(750f, 140f, 850f, 160f), .95f))
        return values.mapIndexed { index, word -> word.copy(index = index) }
    }

    private fun attach(area: Rect?, original: List<Word>, math: CopyOcr.MathEvidence? = null): View {
        if (area != null) assertTrue(BitmapRepository.selectCaptureRegion(image, CaptureSaveRegion.from(area, image.width, image.height)))
        val frame = manager.getOverlayView {} as FrameLayout
        val parent = FrameLayout(host.get()).apply {
            addView(frame, FrameLayout.LayoutParams(500, 500).apply { leftMargin = 30; topMargin = 40 })
        }
        host.get().setContentView(parent); host.visible()
        parent.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        parent.layout(0, 0, 800, 800)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        val node = TextNode("frozen", original.joinToString(" ") { it.text }, Rect(0, 0, 1000, 500), original)
        result.complete(CaptureTextRead(listOf(node), "Fixture", "balanced", 0, image.width, image.height, mathEvidence = math))
        val selection = frame.getChildAt(0)
        await { ReflectionHelpers.getField<Boolean>(manager, "localReadComplete") }
        if (area != null && original.isNotEmpty()) await { selected(selection).isNotEmpty() }
        assertTrue(selection.isAttachedToWindow)
        return selection
    }

    private fun selected(view: View): List<Word> = ReflectionHelpers.getField(view, "selected")
    private fun area(view: View): Rect? = ReflectionHelpers.getField(view, "selectedCaptureArea")
    private fun gesture(view: View, points: List<Pair<Int, Int>>) {
        val geometry = CaptureImageGeometry(image.width, image.height, view.width.toFloat(), view.height.toFloat())
        val started = SystemClock.uptimeMillis()
        points.forEachIndexed { index, point ->
            val action = when (index) { 0 -> MotionEvent.ACTION_DOWN; points.lastIndex -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
            val event = MotionEvent.obtain(started, started + index * 20L, action,
                geometry.viewX(point.first), geometry.viewY(point.second), 0)
            try { assertTrue(view.onTouchEvent(event)) } finally { event.recycle() }
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
    }
    private fun drawArea(view: View, rectangle: Rect = tableArea, closed: Boolean = false) {
        val points = if (closed) listOf(rectangle.left to rectangle.top, rectangle.right to rectangle.top,
            rectangle.right to rectangle.bottom, rectangle.left to rectangle.bottom, rectangle.left to rectangle.top)
        else listOf(rectangle.left to rectangle.top, rectangle.right to rectangle.bottom)
        gesture(view, points)
    }
    private fun math() = CopyOcr.MathEvidence(image.width, image.height, true, true,
        listOf(CopyOcr.MathLine("x² + y² = z²", Rect(120, 120, 600, 230), .90f, false)))
    private fun formulaReader(read: suspend (Context, Bitmap, Rect, FormulaCancellation, () -> Boolean) -> String) {
        ReflectionHelpers.setField(manager, "formulaReader", read)
    }
    private fun copyButton(view: View): Button {
        val popup: PopupWindow? = ReflectionHelpers.getField(view, "popup")
        if (popup == null) view.javaClass.getDeclaredMethod("showPopup").apply { isAccessible = true }.invoke(view)
        val active: PopupWindow = ReflectionHelpers.getField(view, "popup")
        fun buttons(node: View): Sequence<Button> = sequence {
            if (node is Button) yield(node)
            if (node is ViewGroup) for (index in 0 until node.childCount) yieldAll(buttons(node.getChildAt(index)))
        }
        // Still require exactly one real Copy button, and click its production listener.
        return buttons(active.contentView).single { it.text.toString() == "Copy" }
    }
    private fun copy(view: View): Job {
        assertTrue(copyButton(view).performClick())
        return requireNotNull(ReflectionHelpers.getField<Job?>(manager, "copyJob"))
    }

    private fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!condition() && System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
            Thread.sleep(1)
        }
        assertTrue("Owned copy did not settle", condition())
    }
    private fun text() = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
    private fun assertNoRescanOrRecycling() {
        assertEquals(0, unexpectedReads.get())
        assertFalse(image.isRecycled)
    }

    @Test fun acceptedAreaSelectsBothColumnsAndCopiesTsvFromOriginalCoordinates() {
        val original = words(); val boxes = original.map { RectF(it.bounds) }
        val selection = attach(tableArea, original)
        assertEquals(listOf("Item", "Qty", "Color", "Apple", "2", "Red", "Pear", "Green", "Plum", "2", "Blue"),
            selected(selection).map { it.text })
        assertNotEquals("The fixture must exercise fitted display coordinates", original.first().bounds, selected(selection).first().bounds)
        val job = copy(selection)
        await { job.isCompleted }
        assertEquals(tsv, text())
        assertEquals("Copied table", clipboard.primaryClipDescription?.label?.toString())
        assertEquals(boxes, original.map { it.bounds })
        assertNoRescanOrRecycling()
    }

    @Test fun clippedEdgeWordKeepsExactOriginalOcrInsteadOfStructuredTable() {
        val original = words()
        val area = Rect(tableArea).apply { left = 120 }
        val included = original.filter { it.bounds.centerX() >= area.left && it.bounds.centerX() < area.right &&
            it.bounds.centerY() >= area.top && it.bounds.centerY() < area.bottom }
        val selection = attach(area, original)
        val job = copy(selection); await { job.isCompleted }
        assertEquals(CopyOcr.selectionText(included), text())
        assertEquals("Copied text", clipboard.primaryClipDescription?.label?.toString())
        assertNoRescanOrRecycling()
    }

    @Test fun changingSelectionBeforeDispatchPreventsLateClipboardWrite() {
        val selection = attach(tableArea, words())
        val job = copy(selection)
        (selection as CopySelectionState).clearSelection()
        await { job.isCompleted }
        assertEquals("KEEP", text())
        assertNull(ReflectionHelpers.getField<Job?>(manager, "copyJob"))
        assertNoRescanOrRecycling()
    }

    @Test fun releasingOwnerPreventsLateClipboardWriteAndPreservesBorrowedBitmap() {
        val selection = attach(tableArea, words())
        val job = copy(selection)
        manager.release()
        await { job.isCompleted }
        assertEquals("KEEP", text())
        assertNull(ReflectionHelpers.getField<Job?>(manager, "copyJob"))
        assertNoRescanOrRecycling()
    }

    @Test fun emptySpaceRectangleSelectsAllTableColumnsWithoutAnImageSearchCrop() {
        val original = words()
        assertTrue("Fixture must span ordinary word-selection paragraphs", CopySelection.groups(original).size > 1)
        val selection = attach(null, original)
        assertTrue(selected(selection).isEmpty())
        drawArea(selection)
        assertEquals(tableArea, area(selection))
        assertEquals(original.filter { it.text != "OUTSIDE" }.map { it.text }, selected(selection).map { it.text })
        assertNull("Selecting a Copy area must not become an AI image-search crop", BitmapRepository.captureRegion(image))
        val job = copy(selection); await { job.isCompleted }
        assertEquals(tsv, text())
        assertNoRescanOrRecycling()
    }

    @Test fun closedCircleOrRectangleKeepsAccumulatedBoundsWhenReleaseReturnsToStart() {
        val selection = attach(null, words())
        drawArea(selection, closed = true)
        assertEquals(tableArea, area(selection))
        assertEquals(11, selected(selection).size)
        val job = copy(selection); await { job.isCompleted }
        assertEquals(tsv, text())
        assertNoRescanOrRecycling()
    }

    @Test fun wordTapAndHandleStillSelectOrdinaryText() {
        val original = listOf(Word("Hello", 0, 0, 5, RectF(100f, 100f, 150f, 120f), .95f),
            Word("World", 1, 6, 11, RectF(160f, 100f, 210f, 120f), .95f))
        val selection = attach(null, original)
        gesture(selection, listOf(125 to 110, 125 to 110))
        assertEquals(listOf("Hello"), selected(selection).map { it.text })
        assertNull(area(selection))
        gesture(selection, listOf(150 to 120, 190 to 110, 190 to 110))
        assertEquals(listOf("Hello", "World"), selected(selection).map { it.text })
        val job = copy(selection); await { job.isCompleted }
        assertEquals(CopyOcr.selectionText(original), text())
        assertNoRescanOrRecycling()
    }

    @Test fun unrecognizedAreaLeavesClipboardAndShowsTruthfulNoReadableText() {
        val selection = attach(null, emptyList())
        drawArea(selection)
        assertEquals(tableArea, area(selection))
        val job = copy(selection); await { job.isCompleted }
        assertEquals("KEEP", text())
        assertTrue(ReflectionHelpers.getField<String>(manager, "copyNotice").contains("No readable text"))
        assertNoRescanOrRecycling()
    }

    @Test fun zeroAcceptedWordsCanUseOnlyStrongSameScanMathAndOriginalCrop() {
        var calls = 0
        var actualArea: Rect? = null
        formulaReader { _, capture, bounds, _, current ->
            calls++; assertSame(image, capture); assertTrue(current()); actualArea = Rect(bounds)
            "x^{2}+y^{2}=z^{2}"
        }
        val selection = attach(null, emptyList(), math())
        drawArea(selection)
        assertTrue(selected(selection).isEmpty())
        val job = copy(selection); await { job.isCompleted }
        assertEquals(1, calls)
        assertEquals(tableArea, actualArea)
        assertEquals("x^{2}+y^{2}=z^{2}", text())
        assertEquals("Copied LaTeX", clipboard.primaryClipDescription?.label?.toString())
        assertNoRescanOrRecycling()
    }

    @Test fun unavailableMathWithNoAcceptedWordsNeverCopiesRejectedRawText() {
        formulaReader { _, _, _, _, _ -> throw FormulaFailure(FormulaFailure.Code.NOT_INSTALLED) }
        val selection = attach(null, emptyList(), math())
        drawArea(selection)
        val job = copy(selection); await { job.isCompleted }
        assertEquals("KEEP", text())
        assertTrue(ReflectionHelpers.getField<String>(manager, "copyNotice").contains("Clipboard unchanged"))
        assertNoRescanOrRecycling()
    }

    @Test fun unavailableFormulaPreservesExactAcceptedPlaintextFallback() {
        val original = listOf(Word("x²+y²=z²", 0, 0, 8, RectF(100f, 100f, 600f, 150f), .95f))
        formulaReader { _, _, _, _, _ -> throw FormulaFailure(FormulaFailure.Code.NOT_INSTALLED) }
        val selection = attach(null, original)
        drawArea(selection)
        val job = copy(selection); await { job.isCompleted }
        assertEquals(CopyOcr.selectionText(original), text())
        assertEquals("Copied text", clipboard.primaryClipDescription?.label?.toString())
        assertNoRescanOrRecycling()
    }

    @Test fun replacementAreaCancelsLateFormulaWithoutOverwritingClipboard() {
        val started = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>()
        var stillCurrentAfterReturn = true
        formulaReader { _, _, _, _, current ->
            started.complete(Unit)
            withContext(NonCancellable) { finish.await() }
            stillCurrentAfterReturn = current()
            "STALE"
        }
        val selection = attach(null, emptyList(), math())
        drawArea(selection)
        val job = copy(selection); await { started.isCompleted }
        val replacement = Rect(700, 350, 950, 450)
        drawArea(selection, replacement)
        finish.complete(Unit); await { job.isCompleted }
        assertFalse(stillCurrentAfterReturn)
        assertEquals(replacement, area(selection))
        assertEquals("KEEP", text())
        assertNoRescanOrRecycling()
    }

    @Test fun recognitionFinishingAfterLockBeforeBroadcastDoesNotChangeClipboard() {
        val lock = shadowOf(app.getSystemService(android.app.KeyguardManager::class.java))
        val started = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>()
        formulaReader { _, _, _, _, _ ->
            started.complete(Unit)
            finish.await()
            "STALE"
        }
        val selection = attach(null, emptyList(), math())
        drawArea(selection)
        val job = copy(selection); await { started.isCompleted }
        lock.setIsDeviceLocked(true)
        try {
            finish.complete(Unit); await { job.isCompleted }
            assertEquals("KEEP", text())
            assertNull(ReflectionHelpers.getField<Job?>(manager, "copyJob"))
            assertFalse(ReflectionHelpers.getField<Boolean>(manager, "copying"))
            assertNoRescanOrRecycling()
        } finally { lock.setIsDeviceLocked(false) }
    }

    @Test fun alreadyVisibleCopyActionCannotSendWhileKeyguardIsShowing() {
        val lock = shadowOf(app.getSystemService(android.app.KeyguardManager::class.java))
        val selection = attach(null, words())
        drawArea(selection)
        val visible = copyButton(selection)
        lock.setKeyguardLocked(true)
        try {
            assertTrue(visible.performClick())
            assertNull(ReflectionHelpers.getField<Job?>(manager, "copyJob"))
            assertEquals("KEEP", text())
            assertNoRescanOrRecycling()
        } finally { lock.setKeyguardLocked(false) }
    }

    @Test fun closingOwnerCancelsLateAreaFormulaAndKeepsBorrowedImage() {
        val started = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>()
        formulaReader { _, _, _, _, _ ->
            started.complete(Unit); withContext(NonCancellable) { finish.await() }; "STALE"
        }
        val selection = attach(null, emptyList(), math())
        drawArea(selection)
        val job = copy(selection); await { started.isCompleted }
        manager.release(); finish.complete(Unit); await { job.isCompleted }
        assertEquals("KEEP", text())
        assertNoRescanOrRecycling()
    }

    @Test fun pausingOwnerCancelsLateAreaFormulaWithoutFallbackClipboardWrite() {
        val started = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>()
        formulaReader { _, _, _, _, _ ->
            started.complete(Unit); withContext(NonCancellable) { finish.await() }; "STALE"
        }
        val selection = attach(null, emptyList(), math())
        drawArea(selection)
        val job = copy(selection); await { started.isCompleted }
        // Invoke the same callback installed by CaptureWorkLifecycle; no replacement OCR/native work.
        ReflectionHelpers.callInstanceMethod<Unit>(manager, "pauseWork")
        finish.complete(Unit); await { job.isCompleted }
        assertTrue(ReflectionHelpers.getField<Boolean>(manager, "paused"))
        assertEquals("KEEP", text())
        assertNoRescanOrRecycling()
    }

    @Test fun buttonFromRetiredAreaCannotStartCopyForItsOldSnapshot() {
        val selection = attach(null, words())
        drawArea(selection)
        val oldButton = copyButton(selection)
        val replacement = Rect(700, 350, 950, 450)
        drawArea(selection, replacement)
        assertTrue(oldButton.performClick())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
        assertEquals(replacement, area(selection))
        assertNull(ReflectionHelpers.getField<Job?>(manager, "copyJob"))
        assertEquals("KEEP", text())
        assertNoRescanOrRecycling()
    }

    private fun zoomTouch(view: View, action: Int, vararg points: Pair<Int, Pair<Float, Float>>) {
        val properties = points.map { (id, _) -> MotionEvent.PointerProperties().apply {
            this.id = id; toolType = MotionEvent.TOOL_TYPE_FINGER
        } }.toTypedArray()
        val coordinates = points.map { (_, p) -> MotionEvent.PointerCoords().apply {
            x = p.first; y = p.second; pressure = 1f; size = 1f
        } }.toTypedArray()
        val time = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(time, time + 20, action, points.size, properties, coordinates,
            0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
        try { assertTrue(view.onTouchEvent(event)) } finally { event.recycle() }
    }
    private fun zoomTwice(view: View) {
        zoomTouch(view, MotionEvent.ACTION_DOWN, 0 to (150f to 250f))
        zoomTouch(view, MotionEvent.ACTION_MOVE, 0 to (170f to 260f))
        zoomTouch(view, MotionEvent.ACTION_POINTER_DOWN or (1 shl 8), 0 to (150f to 250f), 1 to (350f to 250f))
        zoomTouch(view, MotionEvent.ACTION_MOVE, 0 to (50f to 250f), 1 to (450f to 250f))
        zoomTouch(view, MotionEvent.ACTION_POINTER_UP or (1 shl 8), 0 to (50f to 250f), 1 to (450f to 250f))
        zoomTouch(view, MotionEvent.ACTION_MOVE, 0 to (100f to 300f))
        zoomTouch(view, MotionEvent.ACTION_UP, 0 to (100f to 300f))
    }
    @Test fun pinchCancelsCopySelectionAndFreshAreaKeepsOriginalPixelCoordinates() {
        val original = words()
        val selection = attach(null, original)
        zoomTwice(selection)
        val zoom = ReflectionHelpers.getField<CaptureZoomTransform>(selection, "zoom")
        assertEquals(2f, zoom.zoom, .001f)
        assertNull(area(selection)); assertTrue(selected(selection).isEmpty())
        assertNull(ReflectionHelpers.getField<PopupWindow?>(selection, "popup"))
        assertEquals("KEEP", text())
        val expected = Rect(350, 60, 650, 300)
        zoomTouch(selection, MotionEvent.ACTION_DOWN, 0 to (zoom.viewX(expected.left.toFloat()) to zoom.viewY(expected.top.toFloat())))
        zoomTouch(selection, MotionEvent.ACTION_MOVE, 0 to (zoom.viewX(expected.right.toFloat()) to zoom.viewY(expected.bottom.toFloat())))
        zoomTouch(selection, MotionEvent.ACTION_UP, 0 to (zoom.viewX(expected.right.toFloat()) to zoom.viewY(expected.bottom.toFloat())))
        assertEquals(expected, area(selection))
        assertTrue(selected(selection).isNotEmpty()); assertEquals("KEEP", text())
        assertNoRescanOrRecycling()
    }
    @Test fun copyWordsAndFindKeepOneScreenOriginAfterZoomAndSameSizeRelocation() {
        val line = Any()
        val original = words().map { it.copy(sourceLineKey = line) }
        val selection = attach(null, original)
        zoomTwice(selection)
        val zoom = ReflectionHelpers.getField<CaptureZoomTransform>(selection, "zoom")
        fun checkGeometry(): List<Word> {
            val origin = IntArray(2); selection.getLocationOnScreen(origin)
            assertTrue(origin[0] != 0 || origin[1] != 0)
            val actual = (selection as CopySelectionState).recognizedWords.map { it as Word }
            assertEquals(original.size, actual.size)
            original.zip(actual).forEach { (source, shown) ->
                assertEquals(zoom.viewX(source.bounds.left) + origin[0], shown.bounds.left, .001f)
                assertEquals(zoom.viewY(source.bounds.top) + origin[1], shown.bounds.top, .001f)
                assertEquals(zoom.viewX(source.bounds.right) + origin[0], shown.bounds.right, .001f)
                assertEquals(zoom.viewY(source.bounds.bottom) + origin[1], shown.bounds.bottom, .001f)
                assertSame(line, shown.sourceLineKey)
            }
            return actual
        }
        val before = checkGeometry()
        val find = ReflectionHelpers.getField<CopyFind>(selection, "find")
        ReflectionHelpers.setField(find, "query", "Red")
        val drawing = Bitmap.createBitmap(selection.width, selection.height, Bitmap.Config.ARGB_8888)
        try {
            find.draw(android.graphics.Canvas(drawing))
            val firstFindWords = ReflectionHelpers.getField<List<Word>>(find, "words")
            assertSame(before[0], firstFindWords[0])
            val frame = selection.parent as View
            frame.offsetLeftAndRight(20); frame.offsetTopAndBottom(30)
            selection.draw(android.graphics.Canvas(drawing))
            val after = checkGeometry()
            assertEquals(before[0].bounds.left + 20, after[0].bounds.left, .001f)
            assertEquals(before[0].bounds.top + 30, after[0].bounds.top, .001f)
            val secondFindWords = ReflectionHelpers.getField<List<Word>>(find, "words")
            assertSame(after[0], secondFindWords[0]); assertNotSame(firstFindWords[0], secondFindWords[0])
        } finally { drawing.recycle() }
        assertNoRescanOrRecycling()
    }
    @Test fun swipingCopyBubbleMovesItsDockWithoutRetiringSelectionOrCopying() {
        val selection = attach(tableArea, words())
        val before = selected(selection).map { it.text }
        val copy = copyButton(selection)
        val popup: PopupWindow = ReflectionHelpers.getField(selection, "popup")
        val bubble = popup.contentView
        val position = CaptureToolbarPosition.forCapture(image)
        val started = SystemClock.uptimeMillis()
        for ((index, y) in listOf(24f, -200f, -200f).withIndex()) {
            val event = MotionEvent.obtain(started, started + index * 20L,
                listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP)[index], 30f, y, 0)
            try { bubble.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        assertTrue(position.atTop)
        assertEquals(before, selected(selection).map { it.text })
        assertEquals(tableArea, area(selection)); assertNull(ReflectionHelpers.getField<Job?>(manager, "copyJob"))
        assertSame(popup, ReflectionHelpers.getField<PopupWindow>(selection, "popup"))
        assertTrue(copy.performClick())
        await { text() == tsv }
        assertEquals(tsv, text())
        assertNoRescanOrRecycling()
    }

}
