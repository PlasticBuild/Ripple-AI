/* Copyright (C) 2025 AKS-Labs; SPDX-License-Identifier: GPL-3.0-or-later */
package com.plasticbuild.ripple.ui.components
import android.content.Context
import android.graphics.*
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.*
import com.plasticbuild.ripple.data.BitmapRepository
import com.plasticbuild.ripple.ocr.TesseractEngine
import kotlinx.coroutines.*
import com.plasticbuild.ripple.*
import com.plasticbuild.ripple.formula.FormulaCancellation
import com.plasticbuild.ripple.formula.FormulaFailure
import kotlin.math.*

/**
 * Resolve selected display words in reading order, using the page index assigned
 * during projection. Reject stale geometry as a unit, never copy a partial result.
 */
internal fun selectedCaptureWords(selected: List<Word>, displayed: List<Word>, original: List<Word>): List<Word>? {
    if (displayed.size != original.size) return null
    return selected.map { word ->
        if (displayed.getOrNull(word.index) !== word) return null
        val source = original[word.index]
        source.copy(bounds = RectF(source.bounds))
    }
}

/** One frozen capture: opening Find or another keyboard never captures the app again. */
class CopyTextOverlayManager(private val context: Context, screenshotBitmap: Bitmap?, private val localOnly: Boolean = false,
    private val passivePreparation: Boolean = true) {
    private val screenshot = screenshotBitmap ?: BitmapRepository.getScreenshot()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val recognition = CaptureTextScan<CaptureTextRead>(scope) {
        val capture = screenshot
        if (capture == null || capture.isRecycled) CaptureTextRead.Unavailable
        else TesseractEngine.extractRead(context.applicationContext, capture)
    }
    val processing = ScreenProcessing(context, screenshot, local = { recognition.await().nodes }, allowOnline = !localOnly,
        allowPassivePreparation = passivePreparation)
    private var processingWatch: java.io.Closeable? = null
    private var localNodes: List<TextNode> = emptyList()
    private var localReadComplete = false
    private var scan: Job? = null
    private var scanBusy = false
    private val copyDelivery = CaptureCopyDelivery()
    private var copyJob: Job? = null
    private var copyCancellation: FormulaCancellation? = null
    private var copying = false
    private var copyNotice: String? = null
    private val formulaReader: suspend (Context, Bitmap, Rect, FormulaCancellation, () -> Boolean) -> String =
        { ownerContext, capture, area, cancellation, current ->
            AutomaticFormulaCopy.read(ownerContext, capture, area, cancellation, current)
        }
    private var generation = 0
    private var view: SelectionView? = null
    private val selectionHint = "Select text or circle an area to copy."
    private var status: TextView? = null
    private var toolDock: View? = null
    private var onDismiss: (() -> Unit)? = null
    private var lifecycleWatch: java.io.Closeable? = null
    private var paused = false
    private var released = false
    private var observingLifecycle = false
    private var explicitlyOpened = false
    fun setOcrOnlyMode() = Unit
    /** An explicit Translate action needs this owner's chooser, but does not
     * authorize passive OCR/warmup or the saved online processing defaults.
     */
    fun startProcessingForExplicitTool(expected: Bitmap): Boolean {
        if (released || paused || screenshot !== expected || expected.isRecycled ||
            !ScreenSessionDismissal.captureAllowed(context)) return false
        processing.start()
        return ScreenProcessing.current() === processing
    }
    fun prepareText() {
        if (released) return
        if (lifecycleWatch == null && !observingLifecycle) {
            observingLifecycle = true
            try {
                val watch = CaptureWorkLifecycle.observe(context, Runnable { pauseWork() }, Runnable { resumeWork() })
                if (released) watch.close() else lifecycleWatch = watch
            } finally { observingLifecycle = false }
        }
        if (released) return
        if (!passivePreparation && !explicitlyOpened) return
        if (!paused && screenshot?.isRecycled == false) { recognition.start(); processing.start() }
    }
    private fun pauseWork() {
        if (released || paused) return
        paused = true
        cancelAutomaticCopy()
        generation++; scan?.cancel(); scan = null
        scanBusy = false
        processing.pause(); recognition.pause()
        view?.setProcessing(false)
    }
    private fun resumeWork() {
        if (released || !paused) return
        paused = false
        recognition.resume(); prepareText(); processing.resume()
        if (view != null) {
            if (localNodes.isEmpty()) rescanNodes() else displayNodes()
        }
    }
    /** Smart Scan joins the same frozen-capture job without changing recognition or word boxes. */
    suspend fun recognizedText(): List<TextNode> = recognition.await().nodes
    private val originalTextSelection = screenshot?.let { capture ->
        OriginalCaptureSelection(capture, capture.width, capture.height,
            isCurrent = { !released && screenshot === capture && !capture.isRecycled },
            awaitOriginal = { recognition.await() }, dimensions = { it.inputWidth to it.inputHeight })
    }
    internal suspend fun inspectText(expected: Bitmap): CaptureTextRead =
        checkNotNull(originalTextSelection) { "Capture is unavailable" }.read(expected)

    /** LOCUS and manual rectangles select the same cached ORIGINAL-image words. */
    internal suspend fun inspectArea(expected: Bitmap, area: Rect): AutomaticCaptureCopy.AreaSelection =
        checkNotNull(originalTextSelection) { "Capture is unavailable" }.select(expected,
            OriginalCaptureArea(area.left, area.top, area.right, area.bottom)) { read, original ->
                AutomaticCaptureCopy.prepareArea(read, Rect(original.left, original.top, original.right, original.bottom))
            }
    /** Already displayed local words only; a text search never starts another screen scan. */
    fun cachedTextContext(): String? = localNodes.takeIf { it.isNotEmpty() }
        ?.joinToString("\n") { it.fullText }?.take(SelectedTextSearch.MAX_CONTEXT)
    fun getOverlayView(onDismiss: () -> Unit): View {
        // Opening Copy Text is explicit, and a dormant processor starts in
        // Local mode. Saved online preferences cannot upload the old capture.
        explicitlyOpened = true
        prepareText()
        scan?.cancel(); view?.release(); this.onDismiss = onDismiss
        val frame = FrameLayout(context)
        val selectionArea = screenshot?.let { BitmapRepository.captureRegion(it) }
            ?.let { Rect(it.left, it.top, it.right, it.bottom) }
        val selection = SelectionView(context, selectionArea); view = selection
        frame.addView(selection, FrameLayout.LayoutParams(-1, -1))
        val headerPosition = CaptureToolbarPosition.forHeader(screenshot)
        val header = CaptureToolbarSwipeLayout(context, headerPosition).apply { contentDescription = "Close controls" }
        val closeControl = CloseButton(context) { dismiss() }
        header.passThroughDown = { event ->
            selection.hitsFind(header.x + event.x - selection.x, header.y + event.y - selection.y)
        }
        header.addView(closeControl, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START))
        frame.addView(header, FrameLayout.LayoutParams(-1, dp(48), Gravity.TOP))
        val toolbarPosition = CaptureToolbarPosition.forCapture(screenshot)
        val toolbar = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        status = TextView(context).apply {
            textSize = 16f; setTextColor(ThemeSupport.text(context)); setPadding(dp(16), dp(10), dp(16), dp(10)); background = ThemeSupport.glassDrawable(context)
            setOnClickListener { if (copying) cancelAutomaticCopy() }
            com.plasticbuild.ripple.AppearanceObserver.observe(this) { setTextColor(ThemeSupport.text(context)); background = ThemeSupport.glassDrawable(context) }
        }.also { toolbar.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }) }
        val controls = LinearLayout(context).apply { gravity = Gravity.CENTER; orientation = LinearLayout.HORIZONTAL }
        controls.addView(processing.control(context), LinearLayout.LayoutParams(dp(172), dp(48)))
        toolbar.addView(controls, LinearLayout.LayoutParams(-1, -2))
        val swipeDock = CaptureToolbarSwipeLayout(context, toolbarPosition).apply {
            addView(toolbar, FrameLayout.LayoutParams(-1, -2))
        }.also { toolDock = it }
        frame.addView(swipeDock, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        CaptureToolbarDock.attachPair(frame, swipeDock, toolbarPosition, header, headerPosition)
        processingWatch?.close()
        processingWatch = processing.observe(Runnable { displayNodes() })
        rescanNodes(); return frame
    }
    fun rescanNodes() {
        cancelAutomaticCopy()
        scan?.cancel()
        val current = view ?: return
        val request = ++generation; val capture = screenshot
        localReadComplete = false
        current.clearWords(); status?.visibility = View.VISIBLE
        scanBusy = capture != null && !capture.isRecycled
        current.setProcessing(!paused && scanBusy)
        status?.text = if (capture == null || capture.isRecycled) "Screen capture unavailable" else "Reading screen…"
        if (capture == null || capture.isRecycled) return
        scan = scope.launch {
            var completed = false
            try {
                val nodes = recognition.await().nodes; ensureActive()
                if (request != generation || view !== current) return@launch
                completed = true
                localNodes = nodes; localReadComplete = true; displayNodes()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                android.util.Log.w("CircleCopyOCR", "Screen recognition failed", error)
                if (request == generation && view === current) status?.text = "Could not read this screen"
            } finally {
                if (request == generation && view === current) {
                    scanBusy = false
                    if (completed) displayNodes()
                    else current.setProcessing(!paused && processing.state.value.let { it.preparing && it.copyAssisted })
                }
            }
        }
    }
    private fun displayNodes() {
        val nodes = processing.copyNodes(localNodes)
        view?.setWords(nodes.flatMap { it.words }, localReadComplete)
        val state = processing.state.value
        val detail = state.copyDetail
        if (copying) { view?.setProcessing(true); return }
        status?.text = copyNotice ?: detail ?: if (localNodes.isEmpty() && scanBusy) "Reading screen."
            else if (nodes.isEmpty()) "No readable words. Select text or circle an area to copy."
            else selectionHint
        status?.visibility = if (copyNotice != null || detail != null || nodes.isEmpty() || view?.hasSelection() != true) View.VISIBLE else View.GONE
        view?.setProcessing(!paused && (scanBusy || state.preparing && state.copyAssisted))
    }
    fun dismiss() {
        cancelAutomaticCopy()
        scanBusy = false
        generation++; scan?.cancel(); scan = null; processingWatch?.close(); processingWatch = null; view?.release(); view = null; status = null; toolDock = null
        val callback = onDismiss; onDismiss = null; callback?.invoke()
    }
    fun release() {
        if (released) return
        released = true
        lifecycleWatch?.close(); lifecycleWatch = null
        dismiss(); processing.close(); recognition.close(); scope.cancel()
    }
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
    private fun cancelAutomaticCopy() {
        copyDelivery.invalidate()
        copyCancellation?.cancel(); copyCancellation = null
        copyJob?.cancel(); copyJob = null
        val wasCopying = copying; copying = false
        val hadNotice = copyNotice != null; copyNotice = null
        if (wasCopying || hadNotice) displayNodes()
    }

    private data class CopyCandidate(val kind: AutomaticCaptureCopy.Kind, val text: String,
        val formulaArea: Rect? = null, val unverifiedNumericEvidence: Boolean = false)

    /** Reuse the selected original OCR words; only a detected formula needs another local model. */
    private fun copyAutomatically(selectedWords: List<Word>, selectionView: SelectionView, structuredAllowed: Boolean,
        selectedArea: Rect? = null) {
        val capture = screenshot ?: return
        if (released || paused || capture.isRecycled || view !== selectionView ||
            !selectionView.isAttachedToWindow || selectedWords.isEmpty() && selectedArea == null) return
        cancelAutomaticCopy()
        val request = copyDelivery.begin()
        fun current() = copyDelivery.current(request) && !released && !paused &&
            view === selectionView && selectionView.isAttachedToWindow && !capture.isRecycled
        copyJob = scope.launch {
            var cancellation: FormulaCancellation? = null
            var claimed = false
            try {
                val prepared = withContext(Dispatchers.Default) {
                    if (selectedArea != null) {
                        // The completed primary scan owns raw-math evidence. Assisted or rejected
                        // strings never become accepted clipboard fallback or another OCR request.
                        val plan = inspectArea(capture, Rect(selectedArea))
                        val text = when (plan.kind) {
                            AutomaticCaptureCopy.AreaKind.TEXT, AutomaticCaptureCopy.AreaKind.NONE ->
                                CopyOcr.readNearbyUpsBarcode(capture, selectedArea, plan.text)
                                    ?: if (CopyOcr.canRetryUpsTrackingSelection(selectedArea, plan.text)) {
                                        val latin = CopyOcr.retryUpsTrackingSelection(capture, selectedArea, plan.text)
                                        if (latin != null && 'S' !in latin.substring(2, 8)) latin
                                        else TesseractEngine.readTrackingLine(context, capture, selectedArea, plan.text,
                                            trackingLineAngle(selectedWords), latin ?: CopyOcr.normalizedUpsSelection(plan.text))
                                            ?: latin ?: plan.text
                                    } else plan.text
                            else -> plan.text
                        }
                        CopyCandidate(when (plan.kind) {
                            AutomaticCaptureCopy.AreaKind.TABLE -> AutomaticCaptureCopy.Kind.TABLE
                            AutomaticCaptureCopy.AreaKind.FORMULA -> AutomaticCaptureCopy.Kind.FORMULA
                            AutomaticCaptureCopy.AreaKind.TEXT, AutomaticCaptureCopy.AreaKind.NONE -> AutomaticCaptureCopy.Kind.TEXT
                        }, text, plan.formulaArea?.let(::Rect), plan.unverifiedNumericEvidence && text == plan.text)
                    } else {
                        val plan = if (structuredAllowed) AutomaticCaptureCopy.prepare(selectedWords)
                        else AutomaticCaptureCopy.Selection(AutomaticCaptureCopy.Kind.TEXT, CopyOcr.selectionText(selectedWords))
                        CopyCandidate(plan.kind, plan.text)
                    }
                }
                ensureActive(); if (!current()) return@launch
                var value = if (prepared.kind == AutomaticCaptureCopy.Kind.TEXT && !prepared.unverifiedNumericEvidence)
                    CopyClipboardProse.reflow(prepared.text) else prepared.text
                var label = if (prepared.kind == AutomaticCaptureCopy.Kind.TABLE) "Copied table" else "Copied text"
                var detail: String? = if (prepared.unverifiedNumericEvidence) {
                    if (prepared.text.isBlank()) "No readable text in this area. Clipboard unchanged."
                    else "Copied original text. Some numeric cells were not reliably read."
                } else null
                if (prepared.kind == AutomaticCaptureCopy.Kind.FORMULA) {
                    copying = true
                    status?.apply { text = "Reading formula… Tap to stop"; visibility = View.VISIBLE }
                    selectionView.setProcessing(true)
                    val bounds = RectF().apply { selectedWords.forEach { union(it.bounds) } }
                    val padding = dp(4)
                    val area = prepared.formulaArea?.let(::Rect) ?: Rect((floor(bounds.left).toInt() - padding).coerceAtLeast(0),
                        (floor(bounds.top).toInt() - padding).coerceAtLeast(0),
                        (ceil(bounds.right).toInt() + padding).coerceAtMost(capture.width),
                        (ceil(bounds.bottom).toInt() + padding).coerceAtMost(capture.height))
                    val cancel = FormulaCancellation(120_000).also { cancellation = it; copyCancellation = it }
                    try {
                        value = FormulaCopyDeadline.read(cancel) {
                            formulaReader(context.applicationContext, capture, area, cancel, ::current)
                        }
                        label = "Copied LaTeX"
                        detail = null
                    } catch (stopped: CancellationException) { throw stopped }
                    catch (failure: FormulaFailure) {
                        detail = if (prepared.text.isBlank()) "The formula could not be read. Clipboard unchanged."
                        else if (failure.code == FormulaFailure.Code.NOT_INSTALLED)
                            "Copied original text. The optional formula reader is not installed."
                        else "Copied original text. Formula recognition was unavailable."
                    } catch (_: Exception) { detail = if (prepared.text.isBlank()) "The formula could not be read. Clipboard unchanged."
                        else "Copied original text. Formula recognition was unavailable." }
                    catch (_: LinkageError) { detail = if (prepared.text.isBlank()) "The formula could not be read. Clipboard unchanged."
                        else "Copied original text. Formula recognition was unavailable." }
                }
                ensureActive()
                if (!current()) return@launch
                if (value.isBlank()) {
                    copyNotice = detail ?: "No readable text in this area. Clipboard unchanged."
                    Toast.makeText(context, copyNotice, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                // A lock can precede the screen-off broadcast during formula recognition.
                if (!ScreenSessionDismissal.captureAllowed(context) || !copyDelivery.take(request)) return@launch
                claimed = true
                if (!CaptureClipboard.copySelection(context, capture, label, value, localOnly)) return@launch
                if (detail != null) Toast.makeText(context, detail, Toast.LENGTH_SHORT).show()
            } catch (stopped: CancellationException) { throw stopped }
            catch (_: Exception) {
                if (current() || claimed && copyDelivery.current(request + 1))
                    Toast.makeText(context, "Could not copy this selection. Try again.", Toast.LENGTH_SHORT).show()
            } finally {
                val cancel = cancellation
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { cancel?.close() }
                }
                if (copyCancellation === cancel) copyCancellation = null
                // take() retires a delivered ticket. Never reset a replacement request's UI.
                if (current() || claimed && copyDelivery.current(request + 1)) {
                    copying = false; copyJob = null; displayNodes()
                }
            }
        }
    }

    private fun trackingLineAngle(words: List<Word>): Float {
        val groups = words.filter { it.text.matches(Regex("[A-Z0-9]{2,6}")) }.sortedBy { it.bounds.centerX() }
        if (groups.size < 3) return 0f
        val first = groups.first().bounds
        val last = groups.last().bounds
        val distance = last.centerX() - first.centerX()
        if (distance < maxOf(first.height(), last.height()) * 2) return 0f
        return Math.toDegrees(kotlin.math.atan2((last.centerY() - first.centerY()).toDouble(), distance.toDouble())).toFloat()
    }
    private inner class SelectionView(context: Context, private var initialSelectionArea: Rect?) : View(context), CopySelectionState {
        private val zoom = CaptureZoomTransform(screenshot?.width ?: 1, screenshot?.height ?: 1)
        private val pinch = CapturePinchGesture()
        private val processingEffects = ScreenProcessingEffects(this)
        fun setProcessing(value: Boolean) = processingEffects.setProcessing(value)
        private var original: List<Word> = emptyList()
        private var words: List<Word> = emptyList()
        private val origin = IntArray(2)
        private val currentOrigin = IntArray(2)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val destination = RectF()
        private val anchor = RectF()
        private var contours = Path()
        private var selectionPath = Path()
        private var revealStarted = 0L
        private fun revealSelection() {
            revealStarted = if (CaptureToolbarDock.motionAllowed(context)) android.os.SystemClock.uptimeMillis() else 0L
            invalidate()
        }
        private var selected: List<Word> = emptyList()
        private var selectedEdgeWords = false
        private var selectedCaptureArea: Rect? = null
        private val areaOutline = RectF()
        private val dragBounds = RectF()
        private var areaDragging = false
        private var areaTapWord = -1
        private var selectionRevision = 0L
        private var start = -1; private var end = -1; private var drag = 0
        private var popup: PopupWindow? = null
        private val find = CopyFind(this, this)
        fun hitsFind(x: Float, y: Float) = find.contains(x, y)
        private val showActions = Runnable { if ((selected.isNotEmpty() || selectedCaptureArea != null) && isAttachedToWindow) showPopup() }
        private fun refreshHint() {
            if (view !== this || status?.text != selectionHint) return
            status?.visibility = if (hasSelection() || !hasWindowFocus()) View.GONE else View.VISIBLE
        }
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            refreshHint()
        }
        fun hasSelection() = selected.isNotEmpty() || selectedCaptureArea != null || areaDragging
        init {
            isClickable = true; contentDescription = "Select text or circle an area to copy text, a table or a formula. Word handles still select text to copy, translate or search."
            com.plasticbuild.ripple.AppearanceObserver.observe(this) { invalidate() }
        }
        override fun getRecognizedWords(): List<OcrWord> = words
        fun setWords(value: List<Word>, readComplete: Boolean) {
            val changed = original != value
            if (changed) original = value.toList()
            if (changed || readComplete && initialSelectionArea != null) rebuildGeometry()
        }
        fun clearWords() { original = emptyList(); words = emptyList(); contours.reset(); clearSelection(); find.close(); invalidate() }
        fun release() { processingEffects.close(); removeCallbacks(showActions); find.close(); clearWords(); CopySelection.release() }
        override fun clearSelection() {
            cancelAutomaticCopy()
            selectionRevision++
            selectedEdgeWords = false
            selectedCaptureArea = null; areaOutline.setEmpty(); dragBounds.setEmpty()
            areaDragging = false; areaTapWord = -1
            start = -1; end = -1; drag = 0; selected = emptyList(); selectionPath.reset()
            removeCallbacks(showActions); popup?.dismiss(); popup = null; refreshHint(); invalidate()
        }
        override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) { pinch.interrupt(); rebuildGeometry() }
        override fun onAttachedToWindow() { super.onAttachedToWindow(); rebuildGeometry() }
        override fun onWindowVisibilityChanged(visibility: Int) { super.onWindowVisibilityChanged(visibility); processingEffects.refresh() }
        override fun onDetachedFromWindow() { pinch.cancel(); clearSelection(); find.close(); super.onDetachedFromWindow() }
        private fun refreshRelocatedGeometry() {
            getLocationOnScreen(currentOrigin)
            if (currentOrigin[0] != origin[0] || currentOrigin[1] != origin[1]) {
                pinch.interrupt(); rebuildGeometry()
            }
        }
        private fun rebuildGeometry() {
            clearSelection(); getLocationOnScreen(origin)
            val capture = screenshot
            if (width <= 0 || height <= 0 || capture == null || capture.isRecycled) return
            zoom.resize(width.toFloat(), height.toFloat())
            destination.set(zoom.left, zoom.top, zoom.right, zoom.bottom)
            // CopyFind/CopyHighlights expect screen coordinates and subtract this origin once.
            // Only the display copies use page indices. OCR indices may restart in each node.
            words = original.mapIndexed { index, word -> word.copy(index = index, bounds = RectF(zoom.viewX(word.bounds.left) + origin[0],
                zoom.viewY(word.bounds.top) + origin[1], zoom.viewX(word.bounds.right) + origin[0], zoom.viewY(word.bounds.bottom) + origin[1])) }
            contours = CopyHighlights.path(this, words); invalidate()
            // Reuse the already circled area. A table selection must include its columns,
            // rather than being narrowed to one paragraph by ordinary text-handle rules.
            if (localReadComplete) initialSelectionArea?.let { area ->
                initialSelectionArea = null
                selectArea(area)
            }
        }
        /** Screenshot coordinates only. This selection never invokes the image-search crop path. */
        private fun selectArea(value: Rect) {
            val capture = screenshot ?: return
            val area = Rect(value)
            if (!area.intersect(0, 0, capture.width, capture.height) || area.isEmpty) return
            cancelAutomaticCopy(); selectionRevision++
            selectedCaptureArea = area
            val indices = original.indices.filter { index -> original[index].bounds.let { box ->
                box.width() > 0 && box.height() > 0 && box.centerX() >= area.left && box.centerX() < area.right &&
                    box.centerY() >= area.top && box.centerY() < area.bottom
            } }
            start = indices.firstOrNull() ?: -1; end = indices.lastOrNull() ?: -1
            selected = indices.map(words::get)
            selectedEdgeWords = indices.any { original[it].bounds.let { box ->
                box.left < area.left || box.top < area.top || box.right > area.right || box.bottom > area.bottom
            } }
            areaOutline.set(zoom.viewX(area.left.toFloat()), zoom.viewY(area.top.toFloat()),
                zoom.viewX(area.right.toFloat()), zoom.viewY(area.bottom.toFloat()))
            anchor.set(areaOutline); anchor.offset(origin[0].toFloat(), origin[1].toFloat())
            selectionPath = CopyHighlights.path(this, selected)
            removeCallbacks(showActions); popup?.dismiss(); popup = null; refreshHint(); post(showActions); invalidate()
        }
        private fun beginArea(x: Float, y: Float, nearbyWord: Int) {
            clearSelection()
            if (!destination.contains(x, y)) return
            areaDragging = true; areaTapWord = nearbyWord
            dragBounds.set(x, y, x, y)
            invalidate()
        }
        private fun includeAreaPoint(x: Float, y: Float) {
            val px = x.coerceIn(destination.left, destination.right)
            val py = y.coerceIn(destination.top, destination.bottom)
            dragBounds.set(min(dragBounds.left, px), min(dragBounds.top, py),
                max(dragBounds.right, px), max(dragBounds.bottom, py))
        }
        private fun finishArea(x: Float, y: Float) {
            includeAreaPoint(x, y)
            areaDragging = false
            val nearby = areaTapWord; areaTapWord = -1
            val capture = screenshot ?: return
            if (dragBounds.width() < dp(8) || dragBounds.height() < dp(8)) {
                dragBounds.setEmpty()
                // Retain the old forgiving word-tap hit target without making an
                // empty-space drag near that word become a paragraph-only selection.
                if (nearby in words.indices) select(nearby, nearby, true)
                else { copyNotice = "Select text or circle an area to copy."; displayNodes() }
                invalidate(); return
            }
            val area = Rect(floor(zoom.imageX(dragBounds.left)).toInt().coerceIn(0, capture.width),
                floor(zoom.imageY(dragBounds.top)).toInt().coerceIn(0, capture.height),
                ceil(zoom.imageX(dragBounds.right)).toInt().coerceIn(0, capture.width),
                ceil(zoom.imageY(dragBounds.bottom)).toInt().coerceIn(0, capture.height))
            dragBounds.setEmpty(); selectArea(area)
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            refreshRelocatedGeometry()
            screenshot?.takeUnless { it.isRecycled }?.let { canvas.drawBitmap(it, null, destination, bitmapPaint) }
            canvas.drawColor(0x26000000); paint.style = Paint.Style.FILL
            paint.color = if (ThemeSupport.isDark(context)) 0x24ffffff else 0x18ffffff
            canvas.drawPath(contours, paint)
            val accent = ThemeSupport.accent(context)
            val elapsed = android.os.SystemClock.uptimeMillis() - revealStarted
            val progress = if (revealStarted == 0L || elapsed >= 140L) 1f else elapsed / 140f
            if (progress < 1f) postInvalidateOnAnimation()
            paint.color = (accent and 0x00ffffff) or ((48 + (48 * progress).toInt()) shl 24)
            canvas.drawPath(selectionPath, paint)
            if (areaDragging || selectedCaptureArea != null) {
                paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(2).toFloat(); paint.color = accent
                canvas.drawRoundRect(if (areaDragging) dragBounds else areaOutline, dp(6).toFloat(), dp(6).toFloat(), paint)
                paint.style = Paint.Style.FILL
            }
            if (selected.isNotEmpty()) {
                paint.color = accent
                val first = selected.first().bounds; val last = selected.last().bounds
                canvas.drawCircle(first.left - origin[0], first.bottom - origin[1], dp(7) * (.82f + .18f * progress), paint)
                canvas.drawCircle(last.right - origin[0], last.bottom - origin[1], dp(7) * (.82f + .18f * progress), paint)
            }
            find.draw(canvas)
            processingEffects.draw(canvas)
        }
        private fun select(first: Int, last: Int, showBubble: Boolean) {
            if (first !in words.indices || last !in words.indices) { clearSelection(); return }
            cancelAutomaticCopy(); selectionRevision++
            selectedCaptureArea = null; areaOutline.setEmpty()
            start = first; end = CopySelection.constrain(words, first, last)
            selectedEdgeWords = false
            selected = CopySelection.select(words, start, end).filterIsInstance<Word>()
            selectionPath = CopyHighlights.path(this, selected); anchor.setEmpty(); selected.forEach { anchor.union(it.bounds) }
            popup?.dismiss(); popup = null
            refreshHint()
            if (showBubble) { removeCallbacks(showActions); post(showActions) }; invalidate()
        }
        private fun nearest(x: Float, y: Float, dragging: Boolean): Int {
            var best = -1; var distance = Float.MAX_VALUE
            val sx = x + origin[0]; val sy = y + origin[1]
            words.forEachIndexed { index, word ->
                val bounds = word.bounds
                val dx = max(0f, max(bounds.left - sx, sx - bounds.right)); val dy = max(0f, max(bounds.top - sy, sy - bounds.bottom))
                val next = dx * dx + dy * dy
                if (next < distance) { distance = next; best = index }
            }
            return if (dragging || distance <= dp(12).toFloat().pow(2)) best else -1
        }
        private fun near(x: Float, y: Float, bx: Float, by: Float): Boolean = hypot(x + origin[0] - bx, y + origin[1] - by) <= dp(24)
        override fun performClick(): Boolean { super.performClick(); return true }
        override fun onTouchEvent(event: MotionEvent): Boolean {
            refreshRelocatedGeometry()
            if (pinch.onTouchEvent(event, zoom, {
                // A pending Find press or one-finger circle cannot fire after a pinch.
                val cancelled = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                try { find.touch(cancelled) } finally { cancelled.recycle() }
                clearSelection()
                parent?.requestDisallowInterceptTouchEvent(true)
            }, { rebuildGeometry() })) return true
            if (find.touch(event)) return true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelAutomaticCopy()
                    selectionRevision++
                    removeCallbacks(showActions)
                    val first = selected.firstOrNull()?.bounds; val last = selected.lastOrNull()?.bounds
                    if (selected.isNotEmpty()) { start = selected.first().index; end = selected.last().index }
                    drag = when {
                        first != null && near(event.x, event.y, first.left, first.bottom) -> 1
                        last != null && near(event.x, event.y, last.right, last.bottom) -> 2
                        else -> 0
                    }
                    if (drag == 0) {
                        val index = nearest(event.x, event.y, false)
                        val insideWord = index >= 0 && words[index].bounds.contains(event.x + origin[0], event.y + origin[1])
                        if (!insideWord) beginArea(event.x, event.y, index)
                        else { select(index, index, false); revealSelection(); drag = 2; performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE) }
                    }
                    popup?.dismiss(); popup = null
                }
                MotionEvent.ACTION_MOVE -> if (areaDragging) {
                    for (sample in 0 until event.historySize) includeAreaPoint(event.getHistoricalX(sample), event.getHistoricalY(sample))
                    includeAreaPoint(event.x, event.y); invalidate()
                } else if (drag != 0 && start >= 0) {
                    val index = nearest(event.x, event.y, true)
                    if (index >= 0 && (selectedCaptureArea != null || index != (if (drag == 1) start else end))) {
                        if (drag == 1) select(CopySelection.constrain(words, end, index), end, false)
                        else select(start, CopySelection.constrain(words, start, index), false)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (areaDragging) { finishArea(event.x, event.y); if (selected.isNotEmpty()) revealSelection() }
                    else if (selected.isNotEmpty()) post(showActions)
                    drag = 0; performClick()
                    displayNodes()
                }
                MotionEvent.ACTION_POINTER_DOWN -> if (areaDragging) clearSelection()
                MotionEvent.ACTION_CANCEL -> { if (areaDragging) clearSelection(); drag = 0; removeCallbacks(showActions); cancelAutomaticCopy() }
            }
            return true
        }
        private fun showPopup() {
            if (!isAttachedToWindow || selected.isEmpty() && selectedCaptureArea == null) return
            popup?.dismiss(); popup = null
            val copyWords = selectedCaptureWords(selected, words, original) ?: return
            // Copy, Translate and Search should agree on spacing at every zoom level.
            val text = CopyOcr.selectionText(copyWords)
            val structuredAllowed = !selectedEdgeWords
            val copyArea = selectedCaptureArea?.let(::Rect)
            val revision = selectionRevision
            if (text.isBlank() && copyArea == null) return
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL;setPadding(dp(6), dp(4), dp(6), dp(4)) }
            val actionRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            val scroll = HorizontalScrollView(context).apply { isFillViewport = true; isHorizontalScrollBarEnabled = false; addView(actionRow, FrameLayout.LayoutParams(-2, -1)) }
            row.addView(scroll, LinearLayout.LayoutParams(0, dp(48), 1f))
            val toolbarPosition = CaptureToolbarPosition.forCapture(screenshot)
            // Swiping does not enter action(), which intentionally clears selection.
            val swipeBubble = CaptureToolbarSwipeLayout(context, toolbarPosition).apply {
                contentDescription = "Text selection actions"
                addView(row, FrameLayout.LayoutParams(-1, -2))
            }
            fun refreshBackground() {
                val glass = ThemeSupport.glassDrawable(context)
                val capture = screenshot
                if (capture == null || capture.isRecycled) row.background = glass
                else com.plasticbuild.ripple.CapturePanelBackground.set(row, this@SelectionView, capture,
                    java.util.function.Supplier { destination }, dp(24).toFloat(), glass)
            }
            refreshBackground()
            fun action(label: String, retainSelection: Boolean = false, run: () -> Unit) {
                actionRow.addView(Button(context).apply {
                    this.text = label; isAllCaps = false; textSize = 14f; minWidth = 0; minimumWidth = 0; setPadding(dp(12), 0, dp(12), 0)
                    ThemeSupport.textAction(this, actionRow.childCount == 0)
                    setOnClickListener {
                        if (released || paused || !this@SelectionView.isAttachedToWindow || view !== this@SelectionView ||
                            revision != selectionRevision || !ScreenSessionDismissal.captureAllowed(context)) return@setOnClickListener
                        if (retainSelection) {
                            removeCallbacks(showActions)
                            popup?.dismiss()
                            popup = null
                        } else clearSelection()
                        run()
                    }
                }, LinearLayout.LayoutParams(-2, dp(48), 1f))
            }
            action("Copy") { copyAutomatically(copyWords, this@SelectionView, structuredAllowed, copyArea) }
            if (text.isNotBlank()) {
                action("Translate", retainSelection = true) {
                    // The modal owns the only active provider control until it closes.
                    val previousDock = toolDock?.takeIf { it.visibility == View.VISIBLE }
                    previousDock?.visibility = View.INVISIBLE
                    TextTranslation.open(context, text) {
                        if (previousDock === toolDock) previousDock?.visibility = View.VISIBLE
                        if (!released && !paused && isAttachedToWindow && view === this@SelectionView && revision == selectionRevision) {
                            removeCallbacks(showActions)
                            post(showActions)
                        }
                    }
                }
                action("Search") {
                    val ownerRevision = selectionRevision
                    SearchSupport.open(context, text, cachedTextContext(), null) {
                        !released && !paused && isAttachedToWindow && view === this@SelectionView &&
                            ownerRevision == selectionRevision
                    }
                }
            }
            com.plasticbuild.ripple.AppearanceObserver.observe(row) {
                refreshBackground()
                for (i in 0 until actionRow.childCount) (actionRow.getChildAt(i) as? Button)?.let { ThemeSupport.textAction(it, i == 0) }
            }
            swipeBubble.measure(MeasureSpec.makeMeasureSpec(min(dp(360), CaptureToolbarDock.selectionViewportWidth(this)), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            val popupWidth = swipeBubble.measuredWidth; val popupHeight = swipeBubble.measuredHeight
            val window = PopupWindow(swipeBubble, popupWidth, popupHeight, false)
            val dock = toolDock
            fun place() {
                val bounds = CaptureToolbarDock.selectionBounds(this@SelectionView, dock, toolbarPosition, popupWidth, popupHeight)
                val windowOrigin = IntArray(2); getLocationInWindow(windowOrigin)
                val x = windowOrigin[0] + bounds.left; val y = windowOrigin[1] + bounds.top
                if (window.isShowing) window.update(x, y, popupWidth, popupHeight)
                else window.showAtLocation(this@SelectionView, Gravity.TOP or Gravity.LEFT, x, y)
            }
            val dockLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (window.isShowing) place() }
            dock?.addOnLayoutChangeListener(dockLayout)
            val dockMotion = (dock as? CaptureToolbarSwipeLayout)?.observeDockFrames(Runnable {
                if (window.isShowing) place()
            })
            window.isClippingEnabled = true; window.elevation = dp(8).toFloat()
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            window.setOnDismissListener {
                dock?.removeOnLayoutChangeListener(dockLayout)
                dockMotion?.close()
                com.plasticbuild.ripple.CapturePanelBackground.release(row)
            }
            popup = window
            try { place() }
            catch (error: RuntimeException) {
                dock?.removeOnLayoutChangeListener(dockLayout)
                dockMotion?.close()
                com.plasticbuild.ripple.CapturePanelBackground.release(row)
                popup = null
                android.util.Log.w("CircleCopyOCR", "Selection controls unavailable", error)
            }
        }
    }
}
