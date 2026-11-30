package com.plasticbuild.ripple.ocr
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import com.plasticbuild.ripple.ui.components.TextNode
import com.plasticbuild.ripple.ui.components.Word
import com.googlecode.tesseract.android.TessBaseAPI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import com.plasticbuild.ripple.CopyOcr
import com.plasticbuild.ripple.CopySelection
import com.plasticbuild.ripple.OcrAcceptance
import com.plasticbuild.ripple.OcrProfiles
import com.plasticbuild.ripple.OcrWord
import com.plasticbuild.ripple.CaptureTextRead
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
/** Native fallback for an explicitly imported reader or a failed bundled scan. */
object TesseractEngine {
    private val nativeLock = ReentrantLock()
    private val dataLock = Any()
    private fun interrupted() { if (Thread.currentThread().isInterrupted) throw InterruptedException() }
    fun prepareTessData(context: Context): String = synchronized(dataLock) {
        val directory = File(context.filesDir, "tessdata")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create OCR storage")
        val english = File(directory, "eng.traineddata")
        if (!english.isFile || english.length() == 0L) {
            val temporary = File(directory, "eng.installing")
            try {
                context.assets.open("tessdata/eng.traineddata").use { input -> temporary.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    while (true) { interrupted(); val count = input.read(buffer); if (count < 0) break; output.write(buffer, 0, count) }
                    output.fd.sync()
                } }
                Files.move(temporary.toPath(), english.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally { temporary.delete() }
        }
        context.filesDir.absolutePath
    }
    fun getAvailableModels(context: Context): List<String> = File(context.filesDir, "tessdata").listFiles()
        ?.filter { it.isFile && it.name.endsWith(".traineddata") }
        ?.map { it.name.removeSuffix(".traineddata") }?.plus("eng")?.distinct()?.sorted() ?: listOf("eng")
    fun importModel(context: Context, uri: Uri, callback: (Boolean, String) -> Unit) {
        val app = context.applicationContext
        Thread({
            var result = false; var message = "Could not import OCR model"; var staging: File? = null
            try {
                val name = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null } ?: throw IOException("Missing model name")
                require(name.matches(Regex("[A-Za-z0-9_-]+\\.traineddata"))) { "Choose a .traineddata file" }
                val language = name.removeSuffix(".traineddata")
                staging = File(app.cacheDir, "ocr-import-${System.nanoTime()}")
                val stagedData = File(staging, "tessdata").apply { if (!mkdirs()) throw IOException("Cannot prepare import") }
                val model = File(stagedData, name)
                app.contentResolver.openInputStream(uri)?.use { input -> model.outputStream().use { output ->
                    val buffer = ByteArray(65536); var total = 0L
                    while (true) { val count = input.read(buffer); if (count < 0) break; total += count; if (total > 128L * 1024 * 1024) throw IOException("OCR model is too large"); output.write(buffer, 0, count) }
                    output.fd.sync()
                } } ?: throw IOException("Cannot read OCR model")
                val tester = TessBaseAPI()
                try { if (!tester.init(staging.absolutePath, language)) throw IOException("Invalid OCR language model") } finally { tester.recycle() }
                val destination = File(app.filesDir, "tessdata").apply { mkdirs() }
                synchronized(dataLock) { Files.move(model.toPath(), File(destination, name).toPath(), StandardCopyOption.REPLACE_EXISTING) }
                result = true; message = "Imported ${language.uppercase()} OCR model"
            } catch (error: Exception) { android.util.Log.w("CircleOCR", "Model import failed", error) }
            finally { staging?.deleteRecursively() }
            val success = result; val text = message
            Handler(Looper.getMainLooper()).post { callback(success, text) }
        }, "circle-ocr-import").apply { priority = Thread.MIN_PRIORITY }.start()
    }
    suspend fun extractText(context: Context, bitmap: Bitmap): List<TextNode> = extractRead(context, bitmap).nodes
    internal fun readTrackingLine(context: Context, source: Bitmap, area: Rect, original: String,
        slopeDegrees: Float, expected: String?): String? {
        if (!nativeLock.tryLock(250, TimeUnit.MILLISECONDS)) return null
        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        var reader: TessBaseAPI? = null
        val deadline = SystemClock.elapsedRealtime() + 2_000
        val owner = Thread.currentThread()
        try {
            val image = Bitmap.createBitmap(source, area.left, area.top, area.width(), area.height())
            crop = image
            val factor = (80f / image.height).coerceIn(.75f, 3f).coerceAtMost(1800f / image.width)
            val correctedAngle = slopeDegrees.coerceIn(-12f, 12f)
            val width = (image.width * factor).toInt().coerceAtLeast(1)
            val height = (image.height * factor).toInt().coerceAtLeast(1)
            val extra = (width * kotlin.math.abs(kotlin.math.sin(Math.toRadians(correctedAngle.toDouble())))).toInt()
            val input = Bitmap.createBitmap(width + 32, height + extra + 32, Bitmap.Config.ARGB_8888).also { scaled = it }
            Canvas(input).apply {
                drawColor(Color.WHITE)
                localTransformForTrackingLine(input, image, factor, correctedAngle)
            }
            val tess = TessBaseAPI { if (owner.isInterrupted || SystemClock.elapsedRealtime() >= deadline) reader?.stop() }
            reader = tess
            if (!tess.init(prepareTessData(context), "eng")) return null
            tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SINGLE_LINE)
            tess.setVariable("tessedit_char_whitelist", "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ ")
            tess.setImage(input)
            val raw = tess.getUTF8Text().orEmpty()
            val candidate = CopyOcr.confirmUpsTrackingSelection(raw, original) ?: expected
            if (candidate == null) return null
            if ('S' !in candidate.substring(2, 8)) return candidate
            return compareTrackingSymbols(tess, input, candidate)
        } catch (failure: IOException) {
            return null
        } catch (failure: RuntimeException) {
            return null
        } finally {
            reader?.recycle()
            scaled?.takeUnless { it === crop }?.recycle()
            crop?.takeUnless { it === source }?.recycle()
            nativeLock.unlock()
        }
    }

    private fun compareTrackingSymbols(tess: TessBaseAPI, image: Bitmap, candidate: String): String {
        val iterator = tess.resultIterator ?: return candidate
        val symbols = mutableListOf<Pair<Char, Rect>>()
        val level = TessBaseAPI.PageIteratorLevel.RIL_SYMBOL
        try {
            iterator.begin()
            do {
                val text = iterator.getUTF8Text(level)?.trim().orEmpty()
                val bounds = iterator.getBoundingRect(level)
                if (text.length == 1 && text[0] in '0'..'Z' && text[0].isLetterOrDigit() && bounds != null)
                    symbols += text[0] to bounds
            } while (symbols.size <= 80 && iterator.next(level))
        } finally {
            iterator.delete()
        }
        val identifier = symbols.takeLast(candidate.length)
        if (identifier.size != candidate.length ||
            (2 until candidate.length).any { i ->
                val read = identifier[i].first
                read != candidate[i] && !(i < 8 && candidate[i] == 'S' && read in "5G")
            })
            return candidate
        val boxes = identifier.map { it.second }
        val masks = (TrackingGlyphs.separateRow(image, boxes) ?: boxes).map { TrackingGlyphs.mask(image, it) }
        val fives = (8 until candidate.length).filter { candidate[it] == '5' }.mapNotNull { masks[it] }
        val otherDigits = (8 until candidate.length).filter { candidate[it] != '5' }.mapNotNull { masks[it] }
        val matches = (2 until 8).filter { index ->
            candidate[index] == 'S' && masks[index]?.let {
                TrackingGlyphs.looksLikeRepeatedFive(it, fives, otherDigits)
            } == true
        }
        val index = matches.singleOrNull() ?: return candidate
        val corrected = candidate.replaceRange(index, index + 1, "5")
        return CopyOcr.confirmUpsTrackingSelection(corrected, "") ?: candidate
    }

    private fun Canvas.localTransformForTrackingLine(target: Bitmap, image: Bitmap, factor: Float, slope: Float) {
        translate(target.width / 2f, target.height / 2f)
        rotate(-slope)
        scale(factor, factor)
        drawBitmap(image, -image.width / 2f, -image.height / 2f, Paint(Paint.FILTER_BITMAP_FLAG))
    }
    internal suspend fun extractRead(context: Context, bitmap: Bitmap): CaptureTextRead = runInterruptible(Dispatchers.Default) {
        if (bitmap.isRecycled) return@runInterruptible CaptureTextRead.Unavailable
        val started = SystemClock.elapsedRealtime()
        val app = context.applicationContext
        val selected = app.getSharedPreferences("OcrSettings", Context.MODE_PRIVATE).getString("selected_lang", "eng") ?: "eng"
        val automatic = selected == "eng" || selected == "auto"
        val profile = OcrProfiles.selected(app)
        val report = if (automatic) CopyOcr.inspectScreen(app, bitmap, profile) else null
        val recognized = report?.words
        interrupted()
        val words = if (recognized != null) acceptedWords(recognized) else importedWords(app, bitmap, selected.takeIf { !automatic } ?: "eng")
        CaptureTextRead(nodes(words), if (recognized != null) "Bundled multilingual OCR" else "Tesseract",
            if (recognized != null) profile else selected.takeIf { !automatic } ?: "eng",
            SystemClock.elapsedRealtime() - started, bitmap.width, bitmap.height,
            report?.stages.orEmpty() + if (recognized == null) listOf("Tesseract completed") else emptyList(), report?.warnings.orEmpty(), if (recognized != null) report?.tableEvidence else null,
            if (recognized != null) report?.mathEvidence else null)
    }
    /** Value-only adapter: retain immutable accepted geometry and scan-scoped line identity. */
    internal fun acceptedWords(recognized: List<OcrWord>): List<Word> = recognized.mapIndexed { index, word ->
        Word(word.text(), index, 0, word.text().length, RectF(word.bounds()), word.confidence(), word.sourceLineKey())
    }

    private fun importedWords(context: Context, bitmap: Bitmap, language: String): List<Word> {
        val data = prepareTessData(context); nativeLock.lockInterruptibly()
        try {
            interrupted(); val owner = Thread.currentThread(); val deadline = SystemClock.elapsedRealtime() + 90000L
            var engine: TessBaseAPI? = null
            val tess = TessBaseAPI { if (owner.isInterrupted || SystemClock.elapsedRealtime() >= deadline) engine?.stop() }; engine = tess
            data class NativeWord(val word:Word,val confidence:Float,val pass:Int)
            val candidates=ArrayList<NativeWord>()
            try {
                if (!tess.init(data, language)) throw IOException("Cannot load OCR model: $language")
                tess.setImage(bitmap); tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
                val width = bitmap.width; val height = bitmap.height
                val tileWidth = (width * .6f).toInt().coerceAtLeast(1); val tileHeight = (height * .6f).toInt().coerceAtLeast(1)
                val regions = listOf(Rect(0, 0, width, height), Rect(0, 0, tileWidth, tileHeight), Rect(width - tileWidth, 0, width, tileHeight), Rect(0, height - tileHeight, tileWidth, height), Rect(width - tileWidth, height - tileHeight, width, height))
                for ((pass,region) in regions.withIndex()) {
                    interrupted(); if (SystemClock.elapsedRealtime() >= deadline) throw IOException("OCR timed out")
                    tess.setRectangle(region); tess.getHOCRText(0)
                    interrupted(); if (SystemClock.elapsedRealtime() >= deadline) throw IOException("OCR timed out")
                    val iterator = tess.resultIterator ?: continue
                    try {
                        iterator.begin()
                        do {
                            interrupted()
                            val text = iterator.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD)?.trim().orEmpty()
                            val box = iterator.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_WORD) ?: continue
                            if (text.isEmpty() || box.isEmpty || box.width() < 2) continue
                            val confidence = iterator.confidence(TessBaseAPI.PageIteratorLevel.RIL_WORD) / 100f
                            // Imported-reader results need the same noise checks as the bundled path.
                            if (!OcrAcceptance.word(text, confidence, Float.NaN, -1, 1)) continue
                            val bounds = RectF(box)
                            candidates.add(NativeWord(Word(text,candidates.size,0,text.length,bounds,confidence), confidence, pass))
                        } while (iterator.next(TessBaseAPI.PageIteratorLevel.RIL_WORD))
                    } finally { iterator.delete() }
                }
            } finally { engine = null; tess.recycle() }
            val words=ArrayList<Word>()
            for(candidate in candidates.sortedWith(compareByDescending<NativeWord>{it.confidence}.thenByDescending{it.pass})){
                val bounds=candidate.word.bounds
                val duplicate=words.any{old ->
                    val w=minOf(old.bounds.right,bounds.right)-maxOf(old.bounds.left,bounds.left)
                    val h=minOf(old.bounds.bottom,bounds.bottom)-maxOf(old.bounds.top,bounds.top)
                    w>0 && h>0 && w*h>=minOf(old.bounds.width()*old.bounds.height(),bounds.width()*bounds.height())*.7f
                }
                if(!duplicate)words.add(candidate.word)
            }
            return words.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
        } finally { nativeLock.unlock() }
    }
    private fun nodes(words: List<Word>): List<TextNode> = CopySelection.groups(words).mapIndexed { index, group ->
        val local = group.map { words[it] }; val indexed = CopyOcr.indexedText(local); val bounds = Rect()
        local.forEach { word -> val box = Rect(); word.bounds.roundOut(box); bounds.union(box) }
        TextNode("paragraph-$index", indexed.text, bounds, local.mapIndexed { position, word -> word.copy(index = position, startIndex = indexed.starts[position], endIndex = indexed.ends[position]) })
    }
}
