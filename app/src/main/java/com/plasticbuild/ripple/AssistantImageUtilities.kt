package com.plasticbuild.ripple

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.util.Base64
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** App-owned image operations. Only a complete current user request selects one operation.
 * Original bytes are read locally; outputs use the existing chat file export controls. */
internal object AssistantImageUtilities {
    const val NAME = "Local image tools"
    const val MAX_PIXELS = 4_194_304
    private const val MAX_SIDE = 4096
    private const val MAX_BYTES = 24 * 1024 * 1024
    enum class Operation {
        ROTATE, FLIP, RESIZE, CROP, INVERT, GRAYSCALE, SEPIA, BRIGHTNESS, CONTRAST,
        SATURATION, VIBRANCE, EXPOSURE, GAMMA, HUE, CHANNELS, COLORIZE, DUOTONE,
        THRESHOLD, POSTERIZE, SOLARIZE, CLIP, NOISE, BLUR, SHARPEN, EMBOSS,
        COLOR_EMBOSS, EDGES, EDGE_ENHANCE, DENOISE, EQUALIZE, PIXELATE, VIGNETTE,
        GLOW, TILT_SHIFT, ROUND_CORNERS, PALETTE, HISTOGRAM, PICK_COLOR,
        MERGE, OVERLAY, SPLIT, GRADIENT, RADIAL_GRADIENT, RANDOM_BITMAP,
        REMOVE_COLOR, CENSOR, BLURRED_FRAME, BRIGHTNESS_CONTRAST, HSL, RGB_CHANNELS,
        EQUALIZE_AREA, QR_CODE, PRESET,
    }
    data class Plan(val operation: Operation, val values: List<Double> = emptyList(), val colors: List<Int> = emptyList(), val text: String = "")
    sealed interface Decision {
        data object None : Decision
        data class Clarify(val message: String) : Decision
        data class Run(val plan: Plan, val description: String) : Decision
    }
    private val polite = Regex("^(?:(?:please|can you|could you|would you|help me(?: to)?)\\s+)+", RegexOption.IGNORE_CASE)
    private val number = "([+-]?\\d+(?:\\.\\d+)?)"
    private const val ref = "(?:(?:this|these|the|my|all|attached|selected|each|every)\\s+)*(?:images?|photos?|pictures?|bitmaps?)"
    private const val hex = "(#[0-9a-f]{6})"
    private val hints = Regex("\\b(?:images?|photos?|pictures?|bitmaps?)\\b", RegexOption.IGNORE_CASE)
    private val recognized = Regex("^(?:rotate|flip|mirror|resize|crop|invert|grayscale|greyscale|desaturate|sepia|" +
        "darken|lighten|blur|sharpen|emboss|posterize|solarize|pixelate|denoise|equalize|colorize|" +
        "duotone|threshold|clip|censor|merge|overlay|split|round|remove|add|adjust|set|change|" +
        "extract|get|pick|generate|create|make|detect|enhance|apply)\\b", RegexOption.IGNORE_CASE)

    fun generatesImage(text: String): Boolean = Regex("^(?:create|generate|make) (?:an? )?(?:(?:linear|radial) gradient image|random (?:bitmap|image)|qr code)\\b")
        .containsMatchIn(polite.replaceFirst(text.trim(), "").lowercase(Locale.ROOT))

    fun decide(text: String, sources: List<LumoAttachment>): Decision {
        // The closed detector command owns this turn before the broad image-edit clarification.
        if (ObjectDetectionRequest.requested(text)) return Decision.None
        val exact = polite.replaceFirst(text.trim(), "")
        Regex("^(?:create|generate|make) (?:an? )?qr code(?: image)?(?: size=(\\d+))?(?: for |\\s*:\\s*)([^\\r\\n]+)$", RegexOption.IGNORE_CASE).matchEntire(exact)?.let {
            val size = it.groupValues[1].toDoubleOrNull() ?: 512.0
            val plan = Plan(Operation.QR_CODE, listOf(size), text = it.groupValues[2])
            return when {
                !valid(plan) -> Decision.Clarify("Use a QR size from 128 to 2048 pixels and a nonempty payload up to 2000 UTF-8 bytes.")
                sources.isNotEmpty() -> Decision.Clarify("Generate a QR code in a turn without attachments, so no supplied file is ignored.")
                else -> Decision.Run(plan, "Local image tools: QR code")
            }
        }
        val command = polite.replaceFirst(text.trim().trimEnd('.', '!'), "").lowercase(Locale.ROOT)
        // Explicit binary requests belong to the original-byte file tool, even for an image original.
        if (Regex("\\b(?:binary|raw bytes?|by bytes?|base64)\\b").containsMatchIn(command)) return Decision.None
        if (command.length !in 1..1200 || command.any { it in "\r\n`;\"“”" } ||
            Regex("(?:https?|content|file|intent):|\\b(?:don't|do not|never|pretend|if|unless|then|except|instead|only)\\b").containsMatchIn(command) ||
            !recognized.containsMatchIn(command) || !hints.containsMatchIn(command)) return Decision.None
        fun match(pattern: String) = Regex(pattern).matchEntire(command)
        fun plan(op: Operation, values: List<Double> = emptyList(), colors: List<Int> = emptyList(), payload: String = ""): Decision {
            val p = Plan(op, values, colors, payload)
            if (!valid(p)) return Decision.Clarify("Those image settings are outside the supported limits. Use images up to 4 megapixels and dimensions up to 4096 pixels.")
            val generated = op in setOf(Operation.GRADIENT, Operation.RADIAL_GRADIENT, Operation.RANDOM_BITMAP)
            if (generated && sources.isNotEmpty()) return Decision.Clarify("Generate an image in a turn without attachments, so no supplied image is silently ignored.")
            if (!generated) {
                if (sources.isEmpty()) return Decision.Clarify("Attach the original image, then describe the edit. For example: rotate this image 90 degrees, or blur these images radius 3.")
                if (sources.size > 6 || sources.sumOf { it.bytes.toLong() } > MAX_BYTES)
                    return Decision.Clarify("Choose up to six images totaling 24 MB or less.")
                if (sources.any { !isImage(it) }) return Decision.Clarify("This operation needs static image attachments. Convert other formats to PNG first.")
                if (op == Operation.OVERLAY && sources.size != 2) return Decision.Clarify("Attach exactly two images in order: the background, then the overlay.")
                if (op == Operation.MERGE && sources.size < 2) return Decision.Clarify("Attach at least two images to merge, in the desired order.")
                if (op == Operation.SPLIT && sources.size * values[0].toInt() * values[1].toInt() > 6)
                    return Decision.Clarify("Split into at most six resulting images per turn, including all attached images.")
                if (op == Operation.RGB_CHANNELS && sources.size > 2)
                    return Decision.Clarify("Extract RGB channels from at most two images per turn (six output files).")
            }
            return Decision.Run(p, "Local image tools: ${op.name.lowercase(Locale.ROOT).replace('_', ' ')}")
        }
        match("(?:apply|add) (?:a )?(vintage|clarity|noir|vivid|soft) (?:effect|filter) to $ref")?.let {
            return plan(Operation.PRESET, payload = it.groupValues[1])
        }
        fun numeric(op: Operation, pattern: String): Decision? = match(pattern)?.let { plan(op, listOf(it.groupValues[1].toDouble())) }
        val simple = listOf(
            Operation.INVERT to "(?:invert (?:the )?colors (?:of|in) $ref|invert $ref)",
            Operation.GRAYSCALE to "(?:(?:grayscale|greyscale|desaturate) $ref|make $ref (?:grayscale|greyscale))",
            Operation.SEPIA to "(?:sepia $ref|(?:apply|add) (?:a )?sepia (?:effect|filter) to $ref)",
            Operation.SHARPEN to "sharpen $ref", Operation.EMBOSS to "emboss $ref",
            Operation.COLOR_EMBOSS to "(?:apply|add) (?:a )?color emboss (?:effect|filter) to $ref",
            Operation.EDGES to "(?:detect|extract) (?:the )?edges (?:in|from) $ref",
            Operation.EDGE_ENHANCE to "enhance (?:the )?edges (?:in|of) $ref",
            Operation.DENOISE to "(?:denoise $ref|remove noise from $ref)",
            Operation.EQUALIZE to "equalize $ref", Operation.PALETTE to "(?:get|extract) (?:the )?(?:colors|colours|color palette|colour palette|palette) from $ref",
            Operation.HISTOGRAM to "(?:get|generate|create) (?:the |an? )?histogram (?:of|for) $ref",
            Operation.RGB_CHANNELS to "(?:get|extract) (?:the )?rgb channels from $ref",
            Operation.TILT_SHIFT to "(?:apply|add) (?:a )?tilt[- ]shift (?:effect|filter) to $ref",
        )
        for ((op, pattern) in simple) if (match(pattern) != null) return plan(op)
        match("(?:flip|mirror) $ref (horizontally|vertically)")?.let { return plan(Operation.FLIP, listOf(if (it.groupValues[1] == "vertically") 1.0 else 0.0)) }
        match("rotate $ref (?:by )?$number(?: degrees?)?(?: (clockwise|counterclockwise|anticlockwise))?")?.let {
            return plan(Operation.ROTATE, listOf(it.groupValues[1].toDouble() * if (it.groupValues[2] in setOf("counterclockwise", "anticlockwise")) -1 else 1))
        }
        match("resize $ref to (\\d+)\\s*[x×]\\s*(\\d+)(?: pixels?)?")?.let { return plan(Operation.RESIZE, it.groupValues.drop(1).map(String::toDouble)) }
        match("crop $ref (?:to )?x=(\\d+) y=(\\d+) width=(\\d+) height=(\\d+)")?.let { return plan(Operation.CROP, it.groupValues.drop(1).map(String::toDouble)) }
        match("equalize (?:an? )?area (?:of|in) $ref x=(\\d+) y=(\\d+) width=(\\d+) height=(\\d+)")?.let { return plan(Operation.EQUALIZE_AREA, it.groupValues.drop(1).map(String::toDouble)) }
        match("(?:adjust|set|change) brightness and contrast (?:of|for) $ref brightness=$number contrast=$number")?.let {
            return plan(Operation.BRIGHTNESS_CONTRAST, it.groupValues.drop(1).map(String::toDouble))
        }
        match("(?:adjust|set|change) hsl (?:of|for) $ref hue=$number saturation=$number lightness=$number")?.let {
            return plan(Operation.HSL, it.groupValues.drop(1).map(String::toDouble))
        }
        numeric(Operation.BRIGHTNESS, "(?:adjust|set|change) (?:the )?brightness (?:of|for) $ref (?:by|to) $number%?")?.let { return it }
        match("(darken|lighten) $ref(?: by $number%)?")?.let {
            return plan(Operation.BRIGHTNESS, listOf((it.groupValues[2].toDoubleOrNull() ?: 10.0) * if (it.groupValues[1] == "darken") -1 else 1))
        }
        for ((name, op) in listOf("contrast" to Operation.CONTRAST, "saturation" to Operation.SATURATION,
            "vibrance" to Operation.VIBRANCE, "exposure" to Operation.EXPOSURE, "gamma" to Operation.GAMMA, "hue" to Operation.HUE)) {
            numeric(op, "(?:adjust|set|change) (?:the )?$name (?:of|for) $ref (?:by|to) $number(?:%| degrees?| stops?)?")?.let { return it }
        }
        match("(?:adjust|set|change) (?:the )?channels (?:of|for) $ref red=$number green=$number blue=$number")?.let {
            return plan(Operation.CHANNELS, it.groupValues.drop(1).map(String::toDouble))
        }
        match("colorize $ref (?:with|to) $hex(?: (?:at|strength=)$number%?)?")?.let {
            return plan(Operation.COLORIZE, listOf(it.groupValues[2].toDoubleOrNull() ?: 50.0), listOf(Color.parseColor(it.groupValues[1])))
        }
        match("(?:apply )?duotone (?:to )?$ref (?:with|from) $hex (?:and|to) $hex")?.let {
            return plan(Operation.DUOTONE, colors = it.groupValues.drop(1).map(Color::parseColor))
        }
        for ((verb, op, default) in listOf(Triple("threshold", Operation.THRESHOLD, 128.0), Triple("posterize", Operation.POSTERIZE, 4.0),
            Triple("solarize", Operation.SOLARIZE, 128.0), Triple("clip", Operation.CLIP, 10.0), Triple("blur", Operation.BLUR, 3.0),
            Triple("pixelate", Operation.PIXELATE, 12.0))) {
            match("$verb $ref(?: (?:at|to|radius|levels|block size|amount) $number)?")?.let { return plan(op, listOf(it.groupValues[1].toDoubleOrNull() ?: default)) }
        }
        match("add noise to $ref(?: (?:at|by|amount) $number%?)?")?.let { return plan(Operation.NOISE, listOf(it.groupValues[1].toDoubleOrNull() ?: 10.0)) }
        for ((name, op, default) in listOf(Triple("vignette", Operation.VIGNETTE, 60.0), Triple("glow", Operation.GLOW, 20.0))) {
            match("(?:apply|add) (?:a )?$name (?:effect )?to $ref(?: (?:at|strength) $number%?)?")?.let {
                return plan(op, listOf(it.groupValues[1].toDoubleOrNull() ?: default))
            }
        }
        numeric(Operation.ROUND_CORNERS, "round (?:the )?corners (?:of|on) $ref (?:to|radius) $number(?: pixels?)?")?.let { return it }
        match("pick (?:the )?colou?r from $ref at x=(\\d+) y=(\\d+)")?.let { return plan(Operation.PICK_COLOR, it.groupValues.drop(1).map(String::toDouble)) }
        match("merge $ref (horizontally|vertically)")?.let { return plan(Operation.MERGE, listOf(if (it.groupValues[1] == "vertically") 1.0 else 0.0)) }
        match("overlay $ref(?: (?:at|opacity) $number%)?")?.let { return plan(Operation.OVERLAY, listOf(it.groupValues[1].toDoubleOrNull() ?: 50.0)) }
        match("split $ref (?:into )?(\\d+)\\s*[x×]\\s*(\\d+)(?: (?:tiles|grid))?")?.let { return plan(Operation.SPLIT, it.groupValues.drop(1).map(String::toDouble)) }
        match("(?:create|generate|make) (?:an? )?(linear|radial) gradient image (\\d+)\\s*[x×]\\s*(\\d+) from $hex to $hex")?.let {
            return plan(if (it.groupValues[1] == "radial") Operation.RADIAL_GRADIENT else Operation.GRADIENT,
                listOf(it.groupValues[2].toDouble(), it.groupValues[3].toDouble()), listOf(Color.parseColor(it.groupValues[4]), Color.parseColor(it.groupValues[5])))
        }
        match("(?:create|generate|make) (?:an? )?random (?:bitmap|image) (\\d+)\\s*[x×]\\s*(\\d+)(?: count=(\\d+))?")?.let {
            return plan(Operation.RANDOM_BITMAP, listOf(it.groupValues[1].toDouble(), it.groupValues[2].toDouble(), it.groupValues[3].toDoubleOrNull() ?: 1.0))
        }
        match("remove (?:the )?$hex background from $ref(?: tolerance=$number)?")?.let {
            return plan(Operation.REMOVE_COLOR, listOf(it.groupValues[2].toDoubleOrNull() ?: 10.0), listOf(Color.parseColor(it.groupValues[1])))
        }
        match("censor $ref x=(\\d+) y=(\\d+) width=(\\d+) height=(\\d+)(?: block size=(\\d+))?")?.let {
            return plan(Operation.CENSOR, it.groupValues.drop(1).mapIndexed { index, value -> value.toDoubleOrNull() ?: if (index == 4) 12.0 else 0.0 })
        }
        match("(?:add|create) (?:a )?blurred frame (?:to|for) $ref (?:at|to) (\\d+)\\s*[x×]\\s*(\\d+)")?.let {
            return plan(Operation.BLURRED_FRAME, it.groupValues.drop(1).map(String::toDouble))
        }
        // Recognized image verbs must not silently invent options or run a partial instruction.
        return if (sources.isNotEmpty() || Regex("^(?:rotate|flip|resize|crop|blur|pixelate|posterize|solarize|colorize|duotone)\\b").containsMatchIn(command))
            Decision.Clarify("Specify one image operation with its options. Examples: resize this image to 800x600; crop this image x=0 y=0 width=400 height=300; adjust brightness of this image by 10%; extract colors from these images. Unsupported or combined edits have not run.")
        else Decision.None
    }

    private fun isImage(source: LumoAttachment): Boolean = source.pdf == null &&
        (source.document?.mime in setOf("image/jpeg", "image/png", "image/webp", "image/heic", "image/heif", "image/bmp", "image/avif") ||
            source.document == null && source.images.size == 1)

    internal fun valid(plan: Plan): Boolean {
        if (plan.values.any { !it.isFinite() }) return false
        if (plan.operation !in setOf(Operation.QR_CODE, Operation.PRESET) && plan.text.isNotEmpty()) return false
        fun count(n: Int, c: Int = 0) = plan.values.size == n && plan.colors.size == c
        fun inRange(index: Int, low: Double, high: Double, whole: Boolean = false) =
            plan.values.getOrNull(index)?.let { it in low..high && (!whole || it % 1 == 0.0) } == true
        fun dimensions(offset: Int = 0) = inRange(offset, 1.0, MAX_SIDE.toDouble(), true) &&
            inRange(offset + 1, 1.0, MAX_SIDE.toDouble(), true) && plan.values[offset] * plan.values[offset + 1] <= MAX_PIXELS
        return when (plan.operation) {
            Operation.INVERT, Operation.GRAYSCALE, Operation.SEPIA, Operation.SHARPEN, Operation.EMBOSS,
            Operation.COLOR_EMBOSS, Operation.EDGES, Operation.EDGE_ENHANCE, Operation.DENOISE,
            Operation.EQUALIZE, Operation.PALETTE, Operation.HISTOGRAM, Operation.TILT_SHIFT, Operation.RGB_CHANNELS -> count(0)
            Operation.FLIP, Operation.MERGE -> count(1) && inRange(0, 0.0, 1.0, true)
            Operation.ROTATE, Operation.HUE -> count(1) && inRange(0, -360.0, 360.0)
            Operation.RESIZE, Operation.BLURRED_FRAME -> count(2) && dimensions()
            Operation.RANDOM_BITMAP -> (count(2) || count(3) && inRange(2, 1.0, 6.0, true)) && dimensions()
            Operation.GRADIENT, Operation.RADIAL_GRADIENT -> count(2, 2) && dimensions()
            Operation.CROP, Operation.EQUALIZE_AREA -> count(4) && inRange(0, 0.0, MAX_SIDE.toDouble(), true) && inRange(1, 0.0, MAX_SIDE.toDouble(), true) && dimensions(2)
            Operation.BRIGHTNESS, Operation.CONTRAST, Operation.SATURATION, Operation.VIBRANCE -> count(1) && inRange(0, -100.0, 100.0)
            Operation.EXPOSURE -> count(1) && inRange(0, -5.0, 5.0)
            Operation.GAMMA -> count(1) && inRange(0, .1, 10.0)
            Operation.CHANNELS -> count(3) && (0..2).all { inRange(it, 0.0, 200.0) }
            Operation.BRIGHTNESS_CONTRAST -> count(2) && (0..1).all { inRange(it, -100.0, 100.0) }
            Operation.HSL -> count(3) && inRange(0, -360.0, 360.0) && (1..2).all { inRange(it, -100.0, 100.0) }
            Operation.QR_CODE -> count(1) && inRange(0, 128.0, 2048.0, true) && plan.text.isNotEmpty() && plan.text.toByteArray(Charsets.UTF_8).size <= 2000 && plan.text.none { it == '\u0000' }
            Operation.PRESET -> count(0) && plan.text in setOf("vintage", "clarity", "noir", "vivid", "soft")
            Operation.COLORIZE -> count(1, 1) && inRange(0, 0.0, 100.0)
            Operation.DUOTONE -> count(0, 2)
            Operation.THRESHOLD, Operation.SOLARIZE -> count(1) && inRange(0, 0.0, 255.0, true)
            Operation.POSTERIZE -> count(1) && inRange(0, 2.0, 32.0, true)
            Operation.CLIP -> count(1) && inRange(0, 0.0, 49.0)
            Operation.NOISE, Operation.VIGNETTE, Operation.GLOW, Operation.OVERLAY -> count(1) && inRange(0, 0.0, 100.0)
            Operation.REMOVE_COLOR -> count(1, 1) && inRange(0, 0.0, 100.0)
            Operation.BLUR -> count(1) && inRange(0, 1.0, 20.0, true)
            Operation.PIXELATE -> count(1) && inRange(0, 2.0, 128.0, true)
            Operation.ROUND_CORNERS -> count(1) && inRange(0, 1.0, 2048.0)
            Operation.PICK_COLOR -> count(2) && (0..1).all { inRange(it, 0.0, MAX_SIDE.toDouble(), true) }
            Operation.SPLIT -> count(2) && (0..1).all { inRange(it, 1.0, 6.0, true) } && plan.values[0] * plan.values[1] <= 6
            Operation.CENSOR -> count(5) && inRange(0, 0.0, MAX_SIDE.toDouble(), true) && inRange(1, 0.0, MAX_SIDE.toDouble(), true) &&
                dimensions(2) && inRange(4, 2.0, 128.0, true)
        }
    }

    suspend fun execute(context: Context, plan: Plan, sources: List<LumoAttachment>): List<LumoAttachment> {
        // Ownership survives prompt cancellation while returning from the worker dispatcher.
        val outputs = mutableListOf<LumoAttachment>()
        var handedOff = false
        try {
            val result = withContext(Dispatchers.Default) {
        val request = plan.copy(values = plan.values.toList(), colors = plan.colors.toList())
        if (!LocalUtilitySettings.enabled(context)) throw IOException("Local utility tools are off. Enable them in Settings → AI tools to run this edit.")
        if (!valid(request)) throw IOException("These image settings are invalid.")
        if (sources.size > 6 || sources.sumOf { it.bytes.toLong() } > MAX_BYTES) throw IOException("Choose up to six images totaling 24 MB or less.")
        val isGenerated = request.operation in setOf(Operation.GRADIENT, Operation.RADIAL_GRADIENT, Operation.RANDOM_BITMAP, Operation.QR_CODE)
        if (isGenerated && sources.isNotEmpty() || !isGenerated && (sources.isEmpty() || sources.any { !isImage(it) }))
            throw IOException("Use static image attachments for image edits, or no attachments for generated images.")
        var bytes = 0L
        suspend fun emit(bitmap: Bitmap, name: String) {
            currentCoroutineContext().ensureActive()
            if (!LocalUtilitySettings.enabled(context)) throw IOException("Local utility tools were turned off. No result was retained.")
            val encoded = boundedPng(bitmap)
            try {
                bytes += encoded.size
                if (outputs.size >= 6 || bytes > MAX_BYTES) throw IOException("The result exceeds the six-file or 24 MB chat limit. Choose smaller images.")
                outputs += LumoAttachments.fromBitmap(bitmap, name).copy(document = LumoDocument.fromBytes(encoded, "image/png"))
            } finally { encoded.fill(0) }
        }
        try {
            if (isGenerated) {
                val count = if (request.operation == Operation.RANDOM_BITMAP) request.values.getOrNull(2)?.toInt() ?: 1 else 1
                for (index in 0 until count) {
                    val bitmap = generated(request)
                    try { emit(bitmap, "${request.operation.name.lowercase(Locale.ROOT)}${if (count > 1) "-${index + 1}" else ""}.png") } finally { bitmap.recycle() }
                }
            } else if (request.operation in setOf(Operation.MERGE, Operation.OVERLAY)) {
                val bitmap = composite(request, sources)
                try { emit(bitmap, "${request.operation.name.lowercase(Locale.ROOT)}.png") } finally { bitmap.recycle() }
            } else for (source in sources) {
                currentCoroutineContext().ensureActive()
                val original = decode(source)
                try {
                    val base = source.name.substringBeforeLast('.', source.name).replace(Regex("[^\\p{L}\\p{N} _-]"), "_").take(80).ifBlank { "image" }
                    when (request.operation) {
                        Operation.PALETTE, Operation.HISTOGRAM, Operation.PICK_COLOR -> {
                            val text = analyze(original, request)
                            outputs += LumoAttachment("$base-${request.operation.name.lowercase(Locale.ROOT)}.txt", text = text,
                                document = LumoDocument.fromBytes(text.toByteArray(Charsets.UTF_8), "text/plain"))
                        }
                        Operation.SPLIT -> {
                            val columns = request.values[0].toInt(); val rows = request.values[1].toInt()
                            if (outputs.size + columns * rows > 6 || columns > original.width || rows > original.height)
                                throw IOException("Split into at most six nonempty images per turn.")
                            for (row in 0 until rows) for (column in 0 until columns) {
                                val x = original.width * column / columns; val y = original.height * row / rows
                                val tile = Bitmap.createBitmap(original, x, y, original.width * (column + 1) / columns - x, original.height * (row + 1) / rows - y)
                                try { emit(tile, "$base-${row + 1}-${column + 1}.png") } finally { if (tile !== original) tile.recycle() }
                            }
                        }
                        Operation.RGB_CHANNELS -> {
                            if (outputs.size + 3 > 6) throw IOException("Extract RGB channels from at most two images per turn (six output files).")
                            val row = IntArray(original.width)
                            for ((channel, label) in listOf("red", "green", "blue").withIndex()) {
                                val bitmap = Bitmap.createBitmap(original.width, original.height, Bitmap.Config.ARGB_8888)
                                try {
                                    for (y in 0 until original.height) {
                                        if (y % 16 == 0) currentCoroutineContext().ensureActive()
                                        original.getPixels(row, 0, original.width, 0, y, original.width, 1)
                                        for (x in row.indices) { val c = row[x]; val value = when (channel) { 0 -> Color.red(c); 1 -> Color.green(c); else -> Color.blue(c) }
                                            row[x] = Color.argb(Color.alpha(c), value, value, value) }
                                        bitmap.setPixels(row, 0, original.width, 0, y, original.width, 1)
                                    }
                                    emit(bitmap, "$base-$label-channel.png")
                                } finally { bitmap.recycle() }
                            }
                        }
                        else -> {
                            val result = transform(original, request)
                            try { emit(result, "$base-${request.operation.name.lowercase(Locale.ROOT)}.png") } finally { if (result !== original) result.recycle() }
                        }
                    }
                } finally { original.recycle() }
            }
            currentCoroutineContext().ensureActive()
            if (!LocalUtilitySettings.enabled(context)) throw IOException("Local utility tools were turned off. No result was retained.")
            outputs.toList()
        } catch (failure: Throwable) { outputs.forEach(LumoAttachment::discard); throw failure }
            }
            handedOff = true
            return result
        } finally { if (!handedOff) outputs.forEach(LumoAttachment::discard) }
    }

    private fun boundedPng(bitmap: Bitmap): ByteArray {
        val out = object : ByteArrayOutputStream() {
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                if (count.toLong() + length > 12L * 1024 * 1024) throw IOException("This PNG exceeds the 12 MB file limit.")
                super.write(buffer, offset, length)
            }
            override fun write(value: Int) {
                if (count >= 12 * 1024 * 1024) throw IOException("This PNG exceeds the 12 MB file limit.")
                super.write(value)
            }
        }
        out.use { if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("Could not encode the image."); return it.toByteArray() }
    }

    private fun dimensions(width: Int, height: Int) {
        if (width !in 1..MAX_SIDE || height !in 1..MAX_SIDE || width.toLong() * height > MAX_PIXELS)
            throw IOException("Use static images up to 4 megapixels, with neither side above 4096 pixels. Resize a larger original with file conversion first.")
    }
    private fun decode(source: LumoAttachment, remainingPixels: Long = MAX_PIXELS.toLong()): Bitmap {
        val bytes = source.document?.bytes ?: source.images.singleOrNull()?.let { Base64.decode(it.jpeg, Base64.DEFAULT) }
            ?: throw IOException("Attach the original static image.")
        try {
            if (bytes.size !in 1..12 * 1024 * 1024) throw IOException("Choose an image up to 12 MB.")
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                dimensions(info.size.width, info.size.height)
                if (info.size.width.toLong() * info.size.height > remainingPixels)
                    throw IOException("Merged inputs must total no more than 4 megapixels.")
                if (info.isAnimated) throw IOException("Animated images need file conversion; this editor handles static images.")
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = true
                decoder.setTargetColorSpace(android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB))
            }
        } finally { bytes.fill(0) }
    }

    internal suspend fun transform(original: Bitmap, plan: Plan): Bitmap {
        require(valid(plan)); dimensions(original.width, original.height)
        val v = plan.values
        when (plan.operation) {
            Operation.RESIZE -> return Bitmap.createScaledBitmap(original, v[0].toInt(), v[1].toInt(), true)
            Operation.ROTATE, Operation.FLIP -> {
                val matrix = Matrix().apply {
                    if (plan.operation == Operation.ROTATE) postRotate(v[0].toFloat())
                    else postScale(if (v[0] == 0.0) -1f else 1f, if (v[0] == 1.0) -1f else 1f)
                }
                val bounds = android.graphics.RectF(0f, 0f, original.width.toFloat(), original.height.toFloat())
                matrix.mapRect(bounds); dimensions(kotlin.math.ceil(bounds.width().toDouble()).toInt(), kotlin.math.ceil(bounds.height().toDouble()).toInt())
                return Bitmap.createBitmap(original, 0, 0, original.width, original.height, matrix, true)
            }
            Operation.CROP -> {
                region(original, v)
                return Bitmap.createBitmap(original, v[0].toInt(), v[1].toInt(), v[2].toInt(), v[3].toInt())
            }
            Operation.BLURRED_FRAME -> return blurredFrame(original, v[0].toInt(), v[1].toInt())
            Operation.PRESET -> return preset(original, plan.text)
            else -> Unit
        }
        val w = original.width; val h = original.height
        val input = IntArray(w * h); original.getPixels(input, 0, w, 0, 0, w, h)
        val output = when (plan.operation) {
            Operation.BLUR -> blur(input, w, h, v[0].toInt())
            Operation.SHARPEN, Operation.EDGE_ENHANCE -> {
                val ownerContext = currentCoroutineContext()
                // getPixels made this private copy; reuse it with one row of
                // scratch instead of allocating a second full-frame array.
                SharpenImageKernel.applyOwned(input, w, h) { ownerContext.ensureActive() }
            }
            Operation.EMBOSS, Operation.COLOR_EMBOSS -> convolution(input, w, h, intArrayOf(-2, -1, 0, -1, 1, 1, 0, 1, 2), 128,
                plan.operation == Operation.EMBOSS)
            Operation.EDGES -> convolution(input, w, h, intArrayOf(-1, -1, -1, -1, 8, -1, -1, -1, -1), grayscale = true)
            Operation.DENOISE -> RustImageKernels.median(input, w, h, fallback = { median(input, w, h) })
            Operation.EQUALIZE -> equalize(input)
            Operation.EQUALIZE_AREA -> {
                region(original, v); val x = v[0].toInt(); val y = v[1].toInt(); val width = v[2].toInt(); val height = v[3].toInt()
                val area = IntArray(width * height)
                for (row in 0 until height) input.copyInto(area, row * width, (y + row) * w + x, (y + row) * w + x + width)
                val normalized = equalize(area)
                input.copyOf().also { result -> for (row in 0 until height) normalized.copyInto(result, (y + row) * w + x, row * width, (row + 1) * width) }
            }
            Operation.PIXELATE -> input.copyOf().also { pixelate(it, w, h, 0, 0, w, h, v[0].toInt()) }
            Operation.CENSOR -> { region(original, v); input.copyOf().also { pixelate(it, w, h, v[0].toInt(), v[1].toInt(), v[2].toInt(), v[3].toInt(), v[4].toInt()) } }
            Operation.TILT_SHIFT, Operation.GLOW -> {
                val soft = blur(input, w, h, 4)
                IntArray(input.size) { index ->
                    val blend = if (plan.operation == Operation.GLOW) v[0] / 100 else (abs(index / w - h / 2.0) / max(1.0, h / 2.0) * 1.5 - .25).coerceIn(0.0, 1.0)
                    if (plan.operation == Operation.GLOW) screen(input[index], soft[index], blend) else mix(input[index], soft[index], blend)
                }
            }
            else -> {
                val random = if (plan.operation == Operation.NOISE) SecureRandom() else null
                IntArray(input.size).also { result ->
                    for (y in 0 until h) {
                        if (y % 16 == 0) currentCoroutineContext().ensureActive()
                        for (x in 0 until w) {
                            val index = y * w + x
                            result[index] = when (plan.operation) {
                                Operation.VIGNETTE -> {
                                    val dx = (x - (w - 1) / 2.0) / max(1.0, w / 2.0); val dy = (y - (h - 1) / 2.0) / max(1.0, h / 2.0)
                                    scale(input[index], 1 - min(1.0, (dx * dx + dy * dy) / 2) * v[0] / 100)
                                }
                                Operation.ROUND_CORNERS -> {
                                    val radius = min(v[0], min(w, h) / 2.0)
                                    val dx = max(radius - x - .5, x + .5 - (w - radius)).coerceAtLeast(0.0)
                                    val dy = max(radius - y - .5, y + .5 - (h - radius)).coerceAtLeast(0.0)
                                    if (dx * dx + dy * dy > radius * radius) Color.TRANSPARENT else input[index]
                                }
                                Operation.NOISE -> { val offset = (random!!.nextDouble() * 2 - 1) * 255 * v[0] / 100; channels(input[index]) { it + offset } }
                                else -> pixel(input[index], plan)
                            }
                        }
                    }
                }
            }
        }
        currentCoroutineContext().ensureActive()
        return Bitmap.createBitmap(output, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun region(bitmap: Bitmap, values: List<Double>) {
        if (values[0] + values[2] > bitmap.width || values[1] + values[3] > bitmap.height)
            throw IOException("The selected rectangle extends outside the original image. Coordinates use original image pixels.")
    }
    private suspend fun preset(original: Bitmap, name: String): Bitmap {
        val steps = when (name) {
            "vintage" -> listOf(Plan(Operation.SEPIA), Plan(Operation.CONTRAST, listOf(10.0)), Plan(Operation.VIGNETTE, listOf(35.0)))
            "clarity" -> listOf(Plan(Operation.SHARPEN), Plan(Operation.CONTRAST, listOf(10.0)))
            "noir" -> listOf(Plan(Operation.GRAYSCALE), Plan(Operation.CONTRAST, listOf(35.0)))
            "vivid" -> listOf(Plan(Operation.SATURATION, listOf(20.0)), Plan(Operation.CONTRAST, listOf(10.0)))
            "soft" -> listOf(Plan(Operation.BLUR, listOf(2.0)), Plan(Operation.BRIGHTNESS, listOf(5.0)))
            else -> throw IOException("Choose a supported Ripple image preset.")
        }
        var current = original
        try {
            for (step in steps) {
                currentCoroutineContext().ensureActive()
                val next = transform(current, step)
                if (current !== original && next !== current) current.recycle()
                current = next
            }
            return current
        } catch (failure: Throwable) { if (current !== original) current.recycle(); throw failure }
    }

    internal fun pixel(color: Int, plan: Plan): Int {
        val r = Color.red(color).toDouble(); val g = Color.green(color).toDouble(); val b = Color.blue(color).toDouble()
        val gray = .2126 * r + .7152 * g + .0722 * b
        val amount = plan.values.firstOrNull() ?: 0.0
        fun rgb(red: Double, green: Double, blue: Double) = Color.argb(Color.alpha(color), byte(red), byte(green), byte(blue))
        return when (plan.operation) {
            Operation.INVERT -> rgb(255 - r, 255 - g, 255 - b)
            Operation.GRAYSCALE -> rgb(gray, gray, gray)
            Operation.SEPIA -> rgb(.393 * r + .769 * g + .189 * b, .349 * r + .686 * g + .168 * b, .272 * r + .534 * g + .131 * b)
            Operation.BRIGHTNESS -> channels(color) { it + amount * 2.55 }
            Operation.BRIGHTNESS_CONTRAST -> pixel(pixel(color, Plan(Operation.BRIGHTNESS, listOf(amount))), Plan(Operation.CONTRAST, listOf(plan.values[1])))
            Operation.CONTRAST -> { val c = amount * 2.55; val factor = 259 * (c + 255) / (255 * (259 - c)); channels(color) { factor * (it - 128) + 128 } }
            Operation.SATURATION, Operation.VIBRANCE -> {
                val factor = if (plan.operation == Operation.SATURATION) 1 + amount / 100 else 1 + amount / 100 * (1 - (max(r, max(g, b)) - min(r, min(g, b))) / 255)
                rgb(gray + (r - gray) * factor, gray + (g - gray) * factor, gray + (b - gray) * factor)
            }
            Operation.EXPOSURE -> scale(color, 2.0.pow(amount))
            Operation.GAMMA -> channels(color) { 255 * (it / 255).pow(1 / amount) }
            Operation.HUE -> {
                val hsv = FloatArray(3); Color.colorToHSV(color, hsv); hsv[0] = ((hsv[0] + amount.toFloat()) % 360 + 360) % 360
                Color.HSVToColor(Color.alpha(color), hsv)
            }
            Operation.HSL -> hsl(color, plan.values[0], plan.values[1], plan.values[2])
            Operation.CHANNELS -> rgb(r * plan.values[0] / 100, g * plan.values[1] / 100, b * plan.values[2] / 100)
            Operation.COLORIZE -> mix(color, Color.argb(Color.alpha(color), Color.red(plan.colors[0]), Color.green(plan.colors[0]), Color.blue(plan.colors[0])), amount / 100)
            Operation.DUOTONE -> mix(plan.colors[0], plan.colors[1], gray / 255).let { Color.argb(Color.alpha(color), Color.red(it), Color.green(it), Color.blue(it)) }
            Operation.THRESHOLD -> if (gray >= amount) rgb(255.0, 255.0, 255.0) else rgb(0.0, 0.0, 0.0)
            Operation.POSTERIZE -> channels(color) { (it / 255 * (amount - 1)).roundToInt() * 255.0 / (amount - 1) }
            Operation.SOLARIZE -> channels(color) { if (it >= amount) 255 - it else it }
            Operation.CLIP -> channels(color) { if (it < amount * 2.55) 0.0 else if (it > 255 - amount * 2.55) 255.0 else it }
            Operation.REMOVE_COLOR -> {
                val target = plan.colors[0]
                if (max(abs(r - Color.red(target)), max(abs(g - Color.green(target)), abs(b - Color.blue(target)))) <= amount * 2.55)
                    Color.TRANSPARENT else color
            }
            else -> throw IOException("This pixel operation is unsupported.")
        }
    }
    private fun byte(value: Double) = value.roundToInt().coerceIn(0, 255)
    private inline fun channels(color: Int, transform: (Double) -> Double) = Color.argb(Color.alpha(color),
        byte(transform(Color.red(color).toDouble())), byte(transform(Color.green(color).toDouble())), byte(transform(Color.blue(color).toDouble())))
    private fun scale(color: Int, factor: Double) = channels(color) { it * factor }
    private fun mix(first: Int, second: Int, amount: Double) = Color.argb(Color.alpha(first),
        byte(Color.red(first) * (1 - amount) + Color.red(second) * amount), byte(Color.green(first) * (1 - amount) + Color.green(second) * amount),
        byte(Color.blue(first) * (1 - amount) + Color.blue(second) * amount))
    private fun screen(first: Int, second: Int, amount: Double): Int {
        val screened = Color.rgb(255 - (255 - Color.red(first)) * (255 - Color.red(second)) / 255,
            255 - (255 - Color.green(first)) * (255 - Color.green(second)) / 255, 255 - (255 - Color.blue(first)) * (255 - Color.blue(second)) / 255)
        return mix(first, screened, amount)
    }
    private fun hsl(color: Int, hueShift: Double, saturationShift: Double, lightnessShift: Double): Int {
        val r = Color.red(color) / 255.0; val g = Color.green(color) / 255.0; val b = Color.blue(color) / 255.0
        val high = max(r, max(g, b)); val low = min(r, min(g, b)); val delta = high - low
        val lightness = (high + low) / 2
        val saturation = if (delta == 0.0) 0.0 else delta / (1 - abs(2 * lightness - 1))
        val initialHue = if (delta == 0.0) 0.0 else 60 * when (high) { r -> ((g - b) / delta) % 6; g -> (b - r) / delta + 2; else -> (r - g) / delta + 4 }
        val hue = ((initialHue + hueShift) % 360 + 360) % 360
        val s = (saturation + saturationShift / 100).coerceIn(0.0, 1.0); val l = (lightness + lightnessShift / 100).coerceIn(0.0, 1.0)
        val c = (1 - abs(2 * l - 1)) * s; val x = c * (1 - abs((hue / 60) % 2 - 1)); val m = l - c / 2
        val components = when { hue < 60 -> doubleArrayOf(c, x, 0.0); hue < 120 -> doubleArrayOf(x, c, 0.0); hue < 180 -> doubleArrayOf(0.0, c, x)
            hue < 240 -> doubleArrayOf(0.0, x, c); hue < 300 -> doubleArrayOf(x, 0.0, c); else -> doubleArrayOf(c, 0.0, x) }
        return Color.argb(Color.alpha(color), byte((components[0] + m) * 255), byte((components[1] + m) * 255), byte((components[2] + m) * 255))
    }

    /** Sliding separable box blur, with alpha-weighted channels to avoid dark transparent borders. */
    private suspend fun blur(input: IntArray, w: Int, h: Int, radius: Int): IntArray {
        suspend fun pass(source: IntArray, horizontal: Boolean): IntArray {
            val output = IntArray(source.size); val major = if (horizontal) h else w; val minor = if (horizontal) w else h
            fun index(line: Int, position: Int) = if (horizontal) line * w + position else position * w + line
            for (line in 0 until major) {
                if (line % 16 == 0) currentCoroutineContext().ensureActive()
                var a = 0L; var r = 0L; var g = 0L; var b = 0L
                fun accumulate(position: Int, sign: Int) {
                    val c = source[index(line, position.coerceIn(0, minor - 1))]; val alpha = Color.alpha(c)
                    a += alpha * sign; r += Color.red(c).toLong() * alpha * sign; g += Color.green(c).toLong() * alpha * sign; b += Color.blue(c).toLong() * alpha * sign
                }
                for (offset in -radius..radius) accumulate(offset, 1)
                for (position in 0 until minor) {
                    output[index(line, position)] = if (a == 0L) Color.TRANSPARENT else Color.argb((a / (radius * 2 + 1)).toInt(), (r / a).toInt(), (g / a).toInt(), (b / a).toInt())
                    accumulate(position - radius, -1); accumulate(position + radius + 1, 1)
                }
            }
            return output
        }
        return pass(pass(input, true), false)
    }
    private suspend fun convolution(input: IntArray, w: Int, h: Int, kernel: IntArray, bias: Int = 0, grayscale: Boolean = false): IntArray {
        val result = IntArray(input.size)
        for (y in 0 until h) {
            if (y % 16 == 0) currentCoroutineContext().ensureActive()
            for (x in 0 until w) {
                var r = bias; var g = bias; var b = bias
                for (dy in -1..1) for (dx in -1..1) {
                    val c = input[(y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)]; val k = kernel[(dy + 1) * 3 + dx + 1]
                    r += Color.red(c) * k; g += Color.green(c) * k; b += Color.blue(c) * k
                }
                val c = Color.argb(Color.alpha(input[y * w + x]), r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
                result[y * w + x] = if (grayscale) pixel(c, Plan(Operation.GRAYSCALE)) else c
            }
        }
        return result
    }
    internal suspend fun median(input: IntArray, w: Int, h: Int): IntArray {
        val output = IntArray(input.size); val red = IntArray(9); val green = IntArray(9); val blue = IntArray(9)
        for (y in 0 until h) {
            if (y % 16 == 0) currentCoroutineContext().ensureActive()
            for (x in 0 until w) {
                var index = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val c = input[(y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)]
                    red[index] = Color.red(c); green[index] = Color.green(c); blue[index] = Color.blue(c); index++
                }
                red.sort(); green.sort(); blue.sort(); output[y * w + x] = Color.argb(Color.alpha(input[y * w + x]), red[4], green[4], blue[4])
            }
        }
        return output
    }
    private suspend fun equalize(input: IntArray): IntArray {
        val histograms = Array(3) { IntArray(256) }; var total = 0
        for (index in input.indices) {
            if (index % 16384 == 0) currentCoroutineContext().ensureActive()
            val c = input[index]; if (Color.alpha(c) == 0) continue
            histograms[0][Color.red(c)]++; histograms[1][Color.green(c)]++; histograms[2][Color.blue(c)]++; total++
        }
        val tables = histograms.map { histogram ->
            var cumulative = 0; val first = histogram.firstOrNull { it > 0 } ?: 0
            IntArray(256) { value -> cumulative += histogram[value]; if (total == first) value else ((cumulative - first) * 255L / (total - first)).toInt().coerceIn(0, 255) }
        }
        return IntArray(input.size) { index -> val c = input[index]; Color.argb(Color.alpha(c), tables[0][Color.red(c)], tables[1][Color.green(c)], tables[2][Color.blue(c)]) }
    }
    private suspend fun pixelate(pixels: IntArray, w: Int, h: Int, left: Int, top: Int, width: Int, height: Int, size: Int) {
        require(left >= 0 && top >= 0 && left + width <= w && top + height <= h)
        for (y in top until top + height step size) {
            currentCoroutineContext().ensureActive()
            for (x in left until left + width step size) {
                var a = 0L; var r = 0L; var g = 0L; var b = 0L; var count = 0
                val endX = min(x + size, left + width); val endY = min(y + size, top + height)
                for (py in y until endY) for (px in x until endX) {
                    val c = pixels[py * w + px]; val alpha = Color.alpha(c); a += alpha; r += Color.red(c).toLong() * alpha; g += Color.green(c).toLong() * alpha; b += Color.blue(c).toLong() * alpha; count++
                }
                val c = if (a == 0L) Color.TRANSPARENT else Color.argb((a / count).toInt(), (r / a).toInt(), (g / a).toInt(), (b / a).toInt())
                for (py in y until endY) for (px in x until endX) pixels[py * w + px] = c
            }
        }
    }

    private suspend fun analyze(bitmap: Bitmap, plan: Plan): String {
        if (plan.operation == Operation.PICK_COLOR) {
            val x = plan.values[0].toInt(); val y = plan.values[1].toInt()
            if (x >= bitmap.width || y >= bitmap.height) throw IOException("Choose a pixel inside the original image.")
            val c = bitmap.getPixel(x, y)
            return "Pixel ($x, $y): ${String.format(Locale.ROOT, "#%06X", c and 0xffffff)}; alpha ${Color.alpha(c)}/255. Coordinates use original image pixels."
        }
        val counts = HashMap<Int, Int>(); val hist = Array(4) { IntArray(256) }; val row = IntArray(bitmap.width)
        var visible = 0L
        for (y in 0 until bitmap.height) {
            if (y % 16 == 0) currentCoroutineContext().ensureActive()
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            for (c in row) {
                hist[3][Color.alpha(c)]++; if (Color.alpha(c) == 0) continue
                visible++; hist[0][Color.red(c)]++; hist[1][Color.green(c)]++; hist[2][Color.blue(c)]++
                val bucket = (Color.red(c) shr 4 shl 8) or (Color.green(c) shr 4 shl 4) or (Color.blue(c) shr 4)
                counts[bucket] = (counts[bucket] ?: 0) + 1
            }
        }
        if (plan.operation == Operation.HISTOGRAM) return buildString {
            append("RGBA histogram for ${bitmap.width}x${bitmap.height}. RGB counts exclude fully transparent pixels.\nvalue,red,green,blue,alpha\n")
            for (value in 0..255) append("$value,${hist[0][value]},${hist[1][value]},${hist[2][value]},${hist[3][value]}\n")
        }
        return buildString {
            append("Dominant colors for ${bitmap.width}x${bitmap.height}; 16 levels per channel, up to 8 colors. Fully transparent pixels excluded.\n")
            if (visible == 0L) append("No visible pixels.")
            counts.entries.sortedWith(compareByDescending<Map.Entry<Int, Int>> { it.value }.thenBy { it.key }).take(8).forEach { (bucket, count) ->
                val c = Color.rgb((bucket shr 8 and 15) * 17, (bucket shr 4 and 15) * 17, (bucket and 15) * 17)
                append(String.format(Locale.ROOT, "#%06X: %.2f%%\n", c and 0xffffff, count * 100.0 / visible))
            }
        }
    }
    private suspend fun generated(plan: Plan): Bitmap {
        if (plan.operation == Operation.QR_CODE) {
            val size = plan.values[0].toInt()
            val qr = QRCodeWriter().encode(plan.text, BarcodeFormat.QR_CODE, size, size,
                mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 4))
            if (qr.width != size || qr.height != size)
                throw IOException("This QR payload needs a larger image. Increase the QR size; no cropped code was returned.")
            val pixels = IntArray(size * size) { index -> if (qr[index % size, index / size]) Color.BLACK else Color.WHITE }
            return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
        }
        val w = plan.values[0].toInt(); val h = plan.values[1].toInt(); val random = SecureRandom()
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            if (y % 16 == 0) currentCoroutineContext().ensureActive()
            for (x in 0 until w) pixels[y * w + x] = when (plan.operation) {
                Operation.RANDOM_BITMAP -> Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256))
                Operation.GRADIENT -> mix(plan.colors[0], plan.colors[1], if (w == 1) 0.0 else x.toDouble() / (w - 1))
                else -> { val dx = (x - (w - 1) / 2.0) / max(1.0, (w - 1) / 2.0); val dy = (y - (h - 1) / 2.0) / max(1.0, (h - 1) / 2.0)
                    mix(plan.colors[0], plan.colors[1], sqrt(dx * dx + dy * dy).coerceIn(0.0, 1.0)) }
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }
    private suspend fun composite(plan: Plan, sources: List<LumoAttachment>): Bitmap {
        if (plan.operation == Operation.OVERLAY && sources.size != 2 || plan.operation == Operation.MERGE && sources.size !in 2..6)
            throw IOException("Merge needs two to six images; overlay needs exactly two.")
        val bitmaps = mutableListOf<Bitmap>()
        try {
            var remainingPixels = MAX_PIXELS.toLong()
            for (source in sources) {
                currentCoroutineContext().ensureActive()
                val bitmap = decode(source, remainingPixels)
                bitmaps += bitmap; remainingPixels -= bitmap.width.toLong() * bitmap.height
            }
            val vertical = plan.operation == Operation.MERGE && plan.values[0] == 1.0
            val w = if (plan.operation == Operation.OVERLAY) bitmaps[0].width else if (vertical) bitmaps.maxOf(Bitmap::getWidth) else bitmaps.sumOf(Bitmap::getWidth)
            val h = if (plan.operation == Operation.OVERLAY) bitmaps[0].height else if (vertical) bitmaps.sumOf(Bitmap::getHeight) else bitmaps.maxOf(Bitmap::getHeight)
            dimensions(w, h)
            if (plan.operation == Operation.OVERLAY && (bitmaps[1].width > w || bitmaps[1].height > h)) throw IOException("The overlay must fit within the background. Resize it first.")
            val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(result); var x = 0; var y = 0
                for ((index, bitmap) in bitmaps.withIndex()) {
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                    if (plan.operation == Operation.OVERLAY && index == 1) { paint.alpha = byte(plan.values[0] * 2.55); x = (w - bitmap.width) / 2; y = (h - bitmap.height) / 2 }
                    canvas.drawBitmap(bitmap, x.toFloat(), y.toFloat(), paint)
                    if (plan.operation == Operation.MERGE) { if (vertical) y += bitmap.height else x += bitmap.width }
                }
                return result
            } catch (failure: Throwable) { result.recycle(); throw failure }
        } finally { bitmaps.forEach(Bitmap::recycle) }
    }
    private suspend fun blurredFrame(original: Bitmap, w: Int, h: Int): Bitmap {
        dimensions(w, h)
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(result); val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            val fill = max(w.toDouble() / original.width, h.toDouble() / original.height)
            val scaledW = (original.width * fill).roundToInt(); val scaledH = (original.height * fill).roundToInt()
            canvas.drawBitmap(original, null, Rect((w - scaledW) / 2, (h - scaledH) / 2, (w - scaledW) / 2 + scaledW, (h - scaledH) / 2 + scaledH), paint)
            val pixels = IntArray(w * h); result.getPixels(pixels, 0, w, 0, 0, w, h); result.setPixels(blur(pixels, w, h, 12), 0, w, 0, 0, w, h)
            val fit = min(w.toDouble() / original.width, h.toDouble() / original.height)
            val fitW = (original.width * fit).roundToInt().coerceAtLeast(1); val fitH = (original.height * fit).roundToInt().coerceAtLeast(1)
            canvas.drawBitmap(original, null, Rect((w - fitW) / 2, (h - fitH) / 2, (w - fitW) / 2 + fitW, (h - fitH) / 2 + fitH), paint)
            return result
        } catch (failure: Throwable) { result.recycle(); throw failure }
    }
}
