package com.plasticbuild.ripple

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

/** Original PDF bytes, independent of the thumbnails used by vision models. */
internal class LumoPdf private constructor(private val data: ByteArray) {
    val size get() = data.size
    val id = java.security.MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 255) }
    val bytes get() = data.copyOf()
    override fun equals(other: Any?) = other is LumoPdf && id==other.id && size==other.size
    override fun hashCode() = id.hashCode()
    companion object {
        fun fromBytes(bytes: ByteArray): LumoPdf {
            require(bytes.size in 8..LumoAttachments.MAX_FILE_BYTES && bytes.take(5).toByteArray().contentEquals("%PDF-".toByteArray())) { "This is not a supported PDF file." }
            return LumoPdf(bytes.copyOf())
        }
        /** Borrow the stream; only this factory allocates and retains the private payload. */
        internal fun fromStream(input: InputStream, expectedBytes: Int, checkCurrent: () -> Unit = {}): LumoPdf {
            require(expectedBytes in 8..LumoAttachments.MAX_FILE_BYTES) { "This is not a supported PDF file." }
            val owned = ChatStorageStreams.readPrivateExact(input, expectedBytes, checkCurrent)
            require(owned.take(5).toByteArray().contentEquals("%PDF-".toByteArray())) { "This is not a supported PDF file." }
            val result = LumoPdf(owned)
            checkCurrent()
            return result
        }
    }
}

internal sealed interface PdfEditCommand {
    data class Extract(val pages: String) : PdfEditCommand
    data class Delete(val pages: String) : PdfEditCommand
    data class Reorder(val pages: String) : PdfEditCommand
    data class Rotate(val pages: String, val degrees: Int) : PdfEditCommand
    data object Merge : PdfEditCommand
    data class AddText(val pages: String, val text: String, val position: String = "top") : PdfEditCommand
}
internal data class LocalPdfResult(val text: String, val attachment: LumoAttachment)

/** A closed local tool; only the latest explicit user instruction is parsed, never PDF text. */
internal object LocalPdfTool {
    const val NAME = "PDF editor"
    const val MAX_PAGES = 50
    const val CAPABILITIES = "I can edit attached PDFs on this device and return a new PDF here. Attach a PDF with the paperclip, then send an instruction.\n\n" +
        "• Extract or split pages: Extract PDF pages 2,1 (or 1-3).\n" +
        "• Remove pages: Delete PDF page 2.\n" +
        "• Reorder every page: Reorder PDF pages 3,1,2.\n" +
        "• Rotate: Rotate PDF page 1 clockwise (or 180 degrees / counterclockwise).\n" +
        "• Merge: attach two or more PDFs, then Merge these PDFs. Their attachment order is used.\n" +
        "• Add a visible text line: Add text \"Reviewed\" to PDF page 1; add bottom or center for a different position.\n\n" +
        "Open, save or share the returned PDF. Your original stays unchanged. Follow-up edits use the most recent PDF unless you attach another. Inputs use the existing 12 MB / six-page attachment limit; edited outputs allow up to 50 pages, subject to the chat's 24 MB attachment limit. Additional local document tools support compression, OCR, extraction, format conversion, metadata, password operations and cleanup. Visual editing and certificate signing require your interaction. Changes can invalidate existing digital signatures. No website or model upload is needed for local operations."
    private val polite = Regex("^(?:please|can you|could you|would you|help me(?: to)?)\\s+",RegexOption.IGNORE_CASE)
    private val pageList = "(?:all|[0-9][0-9,\\s-]*)"
    private val unsafe = Regex("^(?:don't|do not|never|pretend|example|if|when)\\b|[\\r\\n`;]|(?:https?|content|file|intent):",RegexOption.IGNORE_CASE)

    fun parse(input: String): PdfEditCommand? {
        if (!CoreTestFeatures.documents) return null
        if(input.length !in 1..1000 || input.any(Char::isISOControl) || unsafe.containsMatchIn(input) || input.trimStart().firstOrNull() in listOf('"','“','‘')) return null
        val value = polite.replaceFirst(input.trim().trimEnd('.','!','?'),"")
            .replace(Regex("\\s+(?:from|in|of) (?:this|the|my|attached) pdf$",RegexOption.IGNORE_CASE),"")
        if(Regex("^(?:merge|combine) (?:these |the |attached |my )?pdfs$",RegexOption.IGNORE_CASE).matches(value)) return PdfEditCommand.Merge
        Regex("^(extract|keep|split|delete|remove|reorder|rearrange) (?:(?:the |attached |my )?pdf )?pages? ($pageList)$",RegexOption.IGNORE_CASE).matchEntire(value)?.let {
            return when(it.groupValues[1].lowercase(Locale.ROOT)) {
                "extract","keep","split" -> PdfEditCommand.Extract(it.groupValues[2])
                "delete","remove" -> PdfEditCommand.Delete(it.groupValues[2])
                else -> PdfEditCommand.Reorder(it.groupValues[2])
            }
        }
        Regex("^rotate (?:(?:the |attached |my )?pdf )?pages? ($pageList) (clockwise|counterclockwise|anticlockwise|90(?: degrees)?(?: clockwise)?|180(?: degrees)?|270(?: degrees)?(?: clockwise)?)$",RegexOption.IGNORE_CASE).matchEntire(value)?.let {
            val direction = it.groupValues[2].lowercase(Locale.ROOT)
            return PdfEditCommand.Rotate(it.groupValues[1],when { direction in setOf("counterclockwise","anticlockwise") || direction.startsWith("270") -> 270; direction.startsWith("180") -> 180; else -> 90 })
        }
        Regex("^(?:add|insert|stamp)(?: text)? [\"“]([^\"”]{1,240})[\"”] (?:to|on) (?:(?:the )?(top|bottom|center) (?:of )?)?(?:pdf )?pages? ($pageList)(?: (?:at |on )?(?:the )?(top|bottom|center))?$",RegexOption.IGNORE_CASE).matchEntire(value)?.let {
            val position = it.groupValues[2].ifBlank { it.groupValues[4] }.ifBlank { "top" }.lowercase(Locale.ROOT)
            return PdfEditCommand.AddText(it.groupValues[3],it.groupValues[1],position)
        }
        return null
    }

    fun handles(input: String, hasPdf: Boolean): Boolean {
        if (!CoreTestFeatures.documents) return false
        if(parse(input)!=null) return true
        val value = polite.replaceFirst(input.trim(),"")
        if(value.trimStart().firstOrNull() in listOf('"','“','‘') || unsafe.containsMatchIn(value)) return false
        val imperative = Regex("^(?:edit|annotate|highlight|redact|mark up|merge|combine|split|extract|keep|organize|organise|reorder|rearrange|compress|reduce|delete|remove|change|replace|rewrite|correct|rotate|add|insert|stamp|sign|fill|unlock)\\b",RegexOption.IGNORE_CASE).containsMatchIn(value)
        val namesPdf=Regex("\\bpdfs?\\b",RegexOption.IGNORE_CASE).containsMatchIn(value)
        // Historical PDFs do not turn unrelated changes to models, assistants or
        // settings into document edits. A contextual fallback must name a PDF part.
        val namesDocumentPart=Regex("\\b(?:pages?|document|text|signatures?|forms?)\\b",RegexOption.IGNORE_CASE).containsMatchIn(value)
        return imperative && (namesPdf || hasPdf && namesDocumentPart)
    }

    internal fun pages(specification: String, count: Int): List<Int> {
        if(specification.equals("all",true)) return (0 until count).toList()
        val selected = mutableListOf<Int>()
        for(part in specification.split(',')) {
            val range = Regex("^\\s*([0-9]{1,3})(?:\\s*-\\s*([0-9]{1,3}))?\\s*$").matchEntire(part) ?: throw IOException("Use page numbers such as 1,3 or 2-4.")
            val start=range.groupValues[1].toInt(); val end=range.groupValues[2].ifEmpty { range.groupValues[1] }.toInt()
            if(start !in 1..count || end !in start..count) throw IOException("Choose pages between 1 and $count in ascending ranges.")
            selected.addAll((start..end).map { it-1 })
            if(selected.size>MAX_PAGES) throw IOException("Choose no more than $MAX_PAGES output pages.")
        }
        if(selected.isEmpty() || selected.distinct().size!=selected.size) throw IOException("List each selected page once.")
        return selected
    }

    suspend fun execute(context: Context, command: PdfEditCommand, attachments: List<LumoAttachment>): LocalPdfResult = withContext(Dispatchers.IO) {
        check(CoreTestFeatures.documents) { "Document tools are disabled in this core test build." }
        PDFBoxResourceLoader.init(context.applicationContext)
        val sources=attachments.filter { it.pdf!=null }
        if(sources.isEmpty()) throw IOException("Attach a PDF with the paperclip, then send the edit instruction.\n\n$CAPABILITIES")
        if(command !is PdfEditCommand.Merge && sources.size!=1) throw IOException("Attach one PDF for this edit, or use Merge these PDFs for multiple files.")
        if(command is PdfEditCommand.Merge && sources.size !in 2..6) throw IOException("Attach two to six PDFs to merge, in the desired order.")
        val opened=mutableListOf<PDDocument>()
        try {
            for(source in sources) {
                currentCoroutineContext().ensureActive()
                val document=PDDocument.load(requireNotNull(source.pdf).bytes)
                opened+=document
                if(document.isEncrypted) throw IOException("Password-protected PDFs are not supported. Attach an unlocked copy.")
                if(document.numberOfPages !in 1..MAX_PAGES) throw IOException("Choose a PDF with 1–$MAX_PAGES pages.")
                if(document.signatureDictionaries.isNotEmpty()) throw IOException("This PDF is digitally signed. Editing would invalidate its signatures; attach an unsigned copy.")
                if(document.documentCatalog.acroForm!=null) throw IOException("Interactive PDF forms are not supported by these edits. Attach a flattened copy.")
            }
            val first=opened.first()
            val output = when(command) {
                PdfEditCommand.Merge -> {
                    if(opened.sumOf { it.numberOfPages }>MAX_PAGES) throw IOException("The merged PDF would exceed $MAX_PAGES pages.")
                    PDDocument().also { target -> try { for(doc in opened) for(page in doc.pages) { currentCoroutineContext().ensureActive();target.importPage(page).resources=page.resources } } catch(failure:Throwable) { target.close();throw failure } }
                }
                is PdfEditCommand.Extract, is PdfEditCommand.Delete, is PdfEditCommand.Reorder -> {
                    val specification=when(command) { is PdfEditCommand.Extract->command.pages;is PdfEditCommand.Delete->command.pages;is PdfEditCommand.Reorder->command.pages;else->error("Unexpected command") }
                    val requested=pages(specification,first.numberOfPages)
                    val order=if(command is PdfEditCommand.Delete)(0 until first.numberOfPages).filter { it !in requested }else requested
                    if(order.isEmpty()) throw IOException("At least one page must remain. The original PDF is unchanged.")
                    if(command is PdfEditCommand.Reorder && order.sorted()!=(0 until first.numberOfPages).toList()) throw IOException("Reorder must list every page exactly once. Use Extract PDF pages to keep a subset.")
                    PDDocument().also { target -> try { for(index in order) { currentCoroutineContext().ensureActive();val page=first.getPage(index);target.importPage(page).resources=page.resources } } catch(failure:Throwable) { target.close();throw failure } }
                }
                is PdfEditCommand.Rotate -> first.also { for(index in pages(command.pages,it.numberOfPages)) { currentCoroutineContext().ensureActive();val page=it.getPage(index);page.rotation=(page.rotation+command.degrees)%360 } }
                is PdfEditCommand.AddText -> first.also { doc ->
                    val font:PDFont= listOf("/system/fonts/Roboto-Regular.ttf","/system/fonts/NotoSans-Regular.ttf").map(::File).firstOrNull(File::isFile)
                        ?.let { PDType0Font.load(doc,it) } ?: PDType1Font.HELVETICA
                    for(index in pages(command.pages,doc.numberOfPages)) {
                        currentCoroutineContext().ensureActive()
                        val page=doc.getPage(index)
                        if(page.rotation%360!=0) throw IOException("Adding text to rotated pages is not supported yet. Rotate that page back first.")
                        val box=page.cropBox
                        val textWidth=try { font.getStringWidth(command.text)/1000f }catch(_:IllegalArgumentException) { throw IOException("The device's PDF font cannot represent that text. Try supported Latin characters.") }
                        val size=minOf(12f,(box.width-72f)/textWidth.coerceAtLeast(.1f))
                        if(size<6f || box.height<100f) throw IOException("That text does not fit this page. Use a shorter line.")
                        val y=when(command.position) { "bottom"->box.lowerLeftY+36f;"center"->box.lowerLeftY+box.height/2;else->box.upperRightY-36f }
                        PDPageContentStream(doc,page,PDPageContentStream.AppendMode.APPEND,true,true).use { stream ->
                            stream.beginText();stream.setFont(font,size);stream.newLineAtOffset(box.lowerLeftX+36f,y);stream.showText(command.text);stream.endText()
                        }
                    }
                }
            }
            try {
                currentCoroutineContext().ensureActive()
                val buffer=ByteArrayOutputStream()
                val bounded=object:OutputStream() {
                    override fun write(value:Int) { if(buffer.size()>=LumoAttachments.MAX_FILE_BYTES)throw IOException("The edited PDF exceeds 12 MB.");buffer.write(value) }
                    override fun write(value:ByteArray,offset:Int,length:Int) { if(buffer.size()+length>LumoAttachments.MAX_FILE_BYTES)throw IOException("The edited PDF exceeds 12 MB.");buffer.write(value,offset,length) }
                }
                output.save(bounded)
                currentCoroutineContext().ensureActive()
                val pdf=LumoPdf.fromBytes(buffer.toByteArray())
                val base=sources.first().name.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N} _-]"),"_").take(100).ifBlank { "Document" }
                LocalPdfResult("Edited PDF ready · ${output.numberOfPages} page${if(output.numberOfPages==1)""else"s"}. The original is unchanged. Open, save or share the new file below.",LumoAttachment("$base-edited.pdf",pdf=pdf))
            } finally { if(output !in opened)output.close() }
        } catch(failure:com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException) {
            throw IOException("Password-protected PDFs are not supported. Attach an unlocked copy.",failure)
        } finally { opened.forEach { runCatching { it.close() } } }
    }
}
