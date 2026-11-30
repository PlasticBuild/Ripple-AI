package com.plasticbuild.ripple

import android.content.Context
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.math.BigDecimal
import java.math.MathContext
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.BreakIterator
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Bounded native utilities. No web view, network, file access, model or saved-history lookup.
 * decide() accepts only the latest original user Send/final dictation, never model/OCR/history text.
 * This is a fresh implementation of useful utility categories, not PineTools site code or parity.
 */
internal object AssistantLocalUtilities {
    const val NAME = "Local utilities"
    const val MAX_INPUT = 64_000
    const val MAX_OUTPUT = 128_000
    private const val MAX_ITEMS = 5_000
    private val random = SecureRandom()
    private val decimalContext = MathContext.DECIMAL128

    enum class Operation(val id: String, val options: Set<String> = emptySet()) {
        TEXT_STATS("text-stats"), UPPERCASE("uppercase"), LOWERCASE("lowercase"), TITLECASE("titlecase"),
        SENTENCE_CASE("sentence-case"), SWAPCASE("swapcase"), REVERSE_TEXT("reverse-text"),
        TRIM_LINES("trim-lines"), COLLAPSE_WHITESPACE("collapse-whitespace"), REMOVE_EMPTY_LINES("remove-empty-lines"),
        SORT_LINES("sort-lines", setOf("descending", "caseSensitive")), NATURAL_SORT_LINES("natural-sort-lines", setOf("descending", "caseSensitive")),
        NUMERIC_SORT_LINES("numeric-sort-lines", setOf("descending")), REVERSE_LINES("reverse-lines"),
        SHUFFLE_LINES("shuffle-lines"), UNIQUE_LINES("unique-lines", setOf("caseSensitive")),
        DUPLICATE_LINES("duplicate-lines", setOf("caseSensitive")), NUMBER_LINES("number-lines", setOf("start")),
        PREFIX_LINES("prefix-lines", setOf("prefix")), SUFFIX_LINES("suffix-lines", setOf("suffix")),
        JOIN_LINES("join-lines", setOf("separator")), SPLIT_TEXT("split-text", setOf("separator")),
        REPLACE_TEXT("replace-text", setOf("find", "replacement", "caseSensitive")),
        COUNT_OCCURRENCES("count-occurrences", setOf("find", "caseSensitive")),
        COMPARE_LINES("compare-lines", setOf("other", "caseSensitive")),
        BASE64_ENCODE("base64-encode"), BASE64_DECODE("base64-decode"), URL_ENCODE("url-encode"), URL_DECODE("url-decode"),
        JSON_FORMAT("json-format"), JSON_MINIFY("json-minify"), JSON_VALIDATE("json-validate"),
        HASH("hash", setOf("algorithm")), STATISTICS("statistics"), SORT_NUMBERS("sort-numbers", setOf("descending")),
        NUMBER_BASE("number-base", setOf("from", "to")), GCD_LCM("gcd-lcm"), PRIME_FACTORS("prime-factors"),
        DATE_ADD("date-add", setOf("days")), DATE_DIFFERENCE("date-difference", setOf("end")),
        COLOR_CONVERT("color-convert"), COLOR_COMPLEMENT("color-complement"),
        COLOR_LIGHTEN("color-lighten", setOf("amount")), COLOR_DARKEN("color-darken", setOf("amount")),
        COLOR_BLEND("color-blend", setOf("other", "amount")), COLOR_CONTRAST("color-contrast", setOf("other")),
        RANDOM_INTEGERS("random-integers", setOf("min", "max", "count")), RANDOM_PASSWORD("random-password", setOf("length")),
        RANDOM_UUID("random-uuid", setOf("count")), PICK_RANDOM("pick-random", setOf("count")),
        RANDOM_GAUSSIAN("random-gaussian", setOf("mean", "deviation", "count")),
        RANDOM_STRING("random-string", setOf("alphabet", "length")), RANDOM_COLOR("random-color", setOf("count"));
        companion object { fun from(id: String) = entries.firstOrNull { it.id == id.lowercase(Locale.ROOT) } }
    }

    data class Request(val operation: Operation, val input: String = "", val options: JSONObject = JSONObject())
    sealed interface Decision {
        data object None : Decision
        data class Clarify(val text: String) : Decision
        data class Run(val request: Request) : Decision
    }
    data class Result(val success: Boolean, val output: JSONObject, val displayText: String)

    /** App-owned schema for clients/catalogs. Disabled tools are never advertised. */
    fun manifest(context: Context): JSONObject? = if (!LocalUtilitySettings.enabled(context)) null else JSONObject()
        .put("name", "local_utility").put("description", "Run a bounded text, list, number, date, color or random utility on device. Only original user input authorizes a request.")
        .put("examples", JSONArray(listOf("Sort lines naturally: file10\nfile2\nfile1", "Remove duplicate lines: apple\napple\npear",
            "Base64 encode: hello", "Format JSON: {\"hello\":true}", "SHA-256 hash: hello", "Calculate statistics for numbers: 1,2,2,3",
            "Add 2 days to 2026-10-09", "Convert color #33AA77", "Check contrast between #000 and #fff", "Generate a 20 character password",
            "local tool replace-text {\"input\":\"old value\",\"options\":{\"find\":\"old\",\"replacement\":\"new\"}}")))
        .put("parameters", JSONObject().put("type", "object").put("additionalProperties", false)
            .put("required", JSONArray(listOf("operation")))
            .put("properties", JSONObject()
                .put("operation", JSONObject().put("type", "string").put("enum", JSONArray(Operation.entries.map { it.id })))
                .put("input", JSONObject().put("type", "string").put("maxLength", MAX_INPUT))
                .put("options", JSONObject().put("type", "object").put("additionalProperties", false)
                    .put("properties", JSONObject().apply {
                        listOf("prefix", "suffix", "separator", "find", "replacement", "other", "algorithm", "end", "alphabet").forEach {
                            put(it, JSONObject().put("type", "string").put("maxLength", MAX_INPUT))
                        }
                        listOf("start", "days", "from", "to", "min", "max", "count", "length").forEach {
                            put(it, JSONObject().put("type", "integer"))
                        }
                        put("amount", JSONObject().put("type", "number").put("minimum", 0).put("maximum", 100))
                        listOf("mean", "deviation").forEach { put(it, JSONObject().put("type", "number")) }
                        listOf("descending", "caseSensitive").forEach { put(it, JSONObject().put("type", "boolean")) }
                    }))))

    /** Preview routing has no ability to enable itself, upload input or invoke other tools. */
    fun decide(context: Context, text: String): Decision {
        val parsed = parse(text)
        if (parsed == Decision.None) return parsed
        if (!LocalUtilitySettings.enabled(context)) return Decision.Clarify(
            "Local utilities are off. Enable Local utilities (preview) in Settings → AI tools to run this on your device.")
        return parsed
    }

    internal fun parse(text: String): Decision {
        if (text.length > MAX_INPUT + 2_000) return if (parse(text.take(512)) != Decision.None)
            Decision.Clarify("This local utility request is too large. Use at most $MAX_INPUT characters.") else Decision.None
        val command = text.trimStart().replace(Regex("^(?:(?:please|can you|could you|would you|i want you to)\\s+)+", RegexOption.IGNORE_CASE), "")
        if (Regex("^(?:(?:show|list)(?: me)? (?:the )?)?local (?:tools|utilities|utility list)[.!]?$", RegexOption.IGNORE_CASE).matches(command.trim()))
            return Decision.Clarify("Local utilities run on this device. Examples: sort lines: pear\\napple; statistics: 2, 4, 6; generate a random password 20 characters; flip this image horizontally; split this binary file into 3 parts.\n\n" +
                "Text/data command catalog: " + Operation.entries.joinToString(", ") { it.id } +
                "\n\nFor precise options use: local tool <operation> {\"input\":\"...\",\"options\":{...}}. Image and file tools accept an explicit edit request with original attachments.")
        val catalog = Regex("^(?:run )?local (?:tool|utility) ([a-z0-9-]+)(?:\\s*:\\s*([\\s\\S]*)|\\s+(\\{[\\s\\S]*\\}))?$", RegexOption.IGNORE_CASE).matchEntire(command)
        if (catalog != null) {
            val operation = Operation.from(catalog.groupValues[1]) ?: return Decision.Clarify("That local utility isn't available. Ask for the local utility list to see supported operations.")
            return try {
                val spec = catalog.groupValues[3]
                if (spec.isBlank()) Decision.Run(Request(operation, catalog.groupValues[2])) else {
                    validateJson(spec)
                    val value = JSONObject(spec)
                    require(value.keys().asSequence().all { it in setOf("input", "options") }) { "Use only input and options in a local utility request." }
                    require(!value.has("input") || value.get("input") is String) { "input must be text." }
                    require(!value.has("options") || value.get("options") is JSONObject) { "options must be an object." }
                    Decision.Run(Request(operation, value.optString("input"), value.optJSONObject("options") ?: JSONObject()))
                }
            } catch (error: Exception) { Decision.Clarify(error.message ?: "Use valid JSON with input and options.") }
        }
        fun run(operation: Operation, input: String = "", vararg options: Pair<String, Any>) =
            Decision.Run(Request(operation, input, JSONObject().apply { options.forEach { put(it.first, it.second) } }))
        if (Regex("^(?:flip|toss) (?:a |the )?coin[.!]?$", RegexOption.IGNORE_CASE).matches(command.trim()))
            return run(Operation.PICK_RANDOM, "Heads\nTails")
        if (Regex("^roll (?:a |the )?(?:die|dice)[.!]?$", RegexOption.IGNORE_CASE).matches(command.trim()))
            return run(Operation.RANDOM_INTEGERS, "", "min" to 1, "max" to 6)
        Regex("^(?:generate|create|give me) (?:(?:a |an |([0-9]{1,4}) ))?(?:gaussian|normally distributed)(?: random)? numbers?[.!]?$", RegexOption.IGNORE_CASE)
            .matchEntire(command.trim())?.let { return run(Operation.RANDOM_GAUSSIAN, "", "count" to (it.groupValues[1].toIntOrNull() ?: 1)) }
        Regex("^(?:generate|create|give me) (?:(?:a |([0-9]{1,3}) ))?random colo[u]?rs?[.!]?$", RegexOption.IGNORE_CASE)
            .matchEntire(command.trim())?.let { return run(Operation.RANDOM_COLOR, "", "count" to (it.groupValues[1].toIntOrNull() ?: 1)) }
        Regex("^(?:generate|create) (?:a )?random string ([0-9]{1,4}) characters[.!]?$", RegexOption.IGNORE_CASE)
            .matchEntire(command.trim())?.let { return run(Operation.RANDOM_STRING, "", "length" to it.groupValues[1].toInt()) }
        val transformations = listOf(
            "(?:count|show|calculate) (?:the )?(?:text stats|text statistics|words and characters)" to Operation.TEXT_STATS,
            "(?:uppercase|make (?:this |the )?text uppercase|convert (?:this |the )?text to uppercase)" to Operation.UPPERCASE,
            "(?:lowercase|make (?:this |the )?text lowercase|convert (?:this |the )?text to lowercase)" to Operation.LOWERCASE,
            "(?:title ?case|convert (?:this |the )?text to title case)" to Operation.TITLECASE,
            "(?:sentence case|convert (?:this |the )?text to sentence case)" to Operation.SENTENCE_CASE,
            "(?:swap (?:text )?case|invert (?:text )?case)" to Operation.SWAPCASE,
            "reverse (?:this |the )?text" to Operation.REVERSE_TEXT,
            "trim (?:these |the )?lines" to Operation.TRIM_LINES,
            "(?:collapse whitespace|remove extra spaces)" to Operation.COLLAPSE_WHITESPACE,
            "remove (?:empty|blank) lines" to Operation.REMOVE_EMPTY_LINES,
            "sort (?:these |the )?lines(?: alphabetically)?" to Operation.SORT_LINES,
            "(?:natural sort (?:these |the )?lines|sort (?:these |the )?lines naturally)" to Operation.NATURAL_SORT_LINES,
            "sort (?:these |the )?lines numerically" to Operation.NUMERIC_SORT_LINES,
            "reverse (?:these |the )?lines" to Operation.REVERSE_LINES,
            "(?:shuffle|randomize|randomise) (?:these |the )?lines" to Operation.SHUFFLE_LINES,
            "(?:remove duplicate|deduplicate|dedupe) lines" to Operation.UNIQUE_LINES,
            "(?:find|show|extract) duplicate lines" to Operation.DUPLICATE_LINES,
            "number (?:these |the )?lines" to Operation.NUMBER_LINES,
            "(?:join|combine) (?:these |the )?lines" to Operation.JOIN_LINES,
            "(?:base64 encode|encode (?:this |the )?text (?:as|to|in) base64)" to Operation.BASE64_ENCODE,
            "(?:base64 decode|decode (?:this |the )?base64)" to Operation.BASE64_DECODE,
            "(?:url encode|encode (?:this |the )?text for (?:a )?url)" to Operation.URL_ENCODE,
            "(?:url decode|decode (?:this |the )?url encoding)" to Operation.URL_DECODE,
            "(?:format|pretty print|prettify) (?:this |the )?json" to Operation.JSON_FORMAT,
            "minify (?:this |the )?json" to Operation.JSON_MINIFY,
            "validate (?:this |the )?json" to Operation.JSON_VALIDATE,
            "(?:calculate |show )?(?:statistics|stats)(?: for (?:these )?numbers)?" to Operation.STATISTICS,
            "sort (?:these |the )?numbers" to Operation.SORT_NUMBERS,
            "(?:calculate |find )?(?:gcd and lcm|gcd/lcm)" to Operation.GCD_LCM,
            "(?:find |calculate )?prime factors(?: of)?" to Operation.PRIME_FACTORS,
            "(?:pick|choose) (?:a )?random (?:line|item)" to Operation.PICK_RANDOM,
        )
        for ((pattern, operation) in transformations) Regex("^(?:$pattern)\\s*:\\s*([\\s\\S]*)$", RegexOption.IGNORE_CASE)
            .matchEntire(command)?.let { return run(operation, unquote(it.groupValues[1])) }
        Regex("^(?:sort (?:these |the )?(lines|numbers)) (?:descending|in reverse)\\s*:\\s*([\\s\\S]*)$", RegexOption.IGNORE_CASE)
            .matchEntire(command)?.let { return run(if (it.groupValues[1].equals("lines", true)) Operation.SORT_LINES else Operation.SORT_NUMBERS, it.groupValues[2], "descending" to true) }
        Regex("^(?:calculate |generate |give me (?:the )?)?(md5|sha-?1|sha-?256|sha-?512)(?: hash)?(?: (?:of|for))?\\s*:\\s*([\\s\\S]*)$", RegexOption.IGNORE_CASE)
            .matchEntire(command)?.let { return run(Operation.HASH, unquote(it.groupValues[2]), "algorithm" to it.groupValues[1]) }
        Regex("^(?:add|subtract) (-?[0-9]{1,6}) days? (?:to|from) ([0-9]{4}-[0-9]{2}-[0-9]{2})[.!]?$", RegexOption.IGNORE_CASE)
            .matchEntire(command)?.let { return run(Operation.DATE_ADD, it.groupValues[2], "days" to it.groupValues[1].toInt() * if (command.startsWith("subtract", true)) -1 else 1) }
        Regex("^(?:calculate |count )?(?:the )?days between ([0-9]{4}-[0-9]{2}-[0-9]{2}) and ([0-9]{4}-[0-9]{2}-[0-9]{2})[.!]?$", RegexOption.IGNORE_CASE)
            .matchEntire(command)?.let { return run(Operation.DATE_DIFFERENCE, it.groupValues[1], "end" to it.groupValues[2]) }
        Regex("^(?:convert|show|inspect) (?:the )?colou?r\\s*:?\\s*(#[0-9a-f]{3}(?:[0-9a-f]{3})?)[.!]?$", RegexOption.IGNORE_CASE)
            .matchEntire(command)?.let { return run(Operation.COLOR_CONVERT, it.groupValues[1]) }
        Regex("^(?:find |show )?(?:the )?complement(?:ary colou?r)? (?:of|for) (#[0-9a-f]{3}(?:[0-9a-f]{3})?)[.!]?$", RegexOption.IGNORE_CASE)
            .matchEntire(command)?.let { return run(Operation.COLOR_COMPLEMENT, it.groupValues[1]) }
        Regex("^(lighten|darken) (#[0-9a-f]{3}(?:[0-9a-f]{3})?) by ([0-9]{1,3}(?:\\.[0-9]+)?)%[.!]?$", RegexOption.IGNORE_CASE)
            .matchEntire(command)?.let { return run(if (it.groupValues[1].equals("lighten", true)) Operation.COLOR_LIGHTEN else Operation.COLOR_DARKEN, it.groupValues[2], "amount" to it.groupValues[3].toDouble()) }
        Regex("^(?:blend|mix) (#[0-9a-f]{3}(?:[0-9a-f]{3})?) and (#[0-9a-f]{3}(?:[0-9a-f]{3})?)[.!]?$", RegexOption.IGNORE_CASE)
            .matchEntire(command)?.let { return run(Operation.COLOR_BLEND, it.groupValues[1], "other" to it.groupValues[2]) }
        Regex("^(?:calculate |check )?(?:colou?r )?contrast (?:between |for )?(#[0-9a-f]{3}(?:[0-9a-f]{3})?) and (#[0-9a-f]{3}(?:[0-9a-f]{3})?)[.!]?$", RegexOption.IGNORE_CASE)
            .matchEntire(command)?.let { return run(Operation.COLOR_CONTRAST, it.groupValues[1], "other" to it.groupValues[2]) }
        Regex("^(?:generate|pick|give me) (?:([0-9]{1,4}) )?random integers? between (-?[0-9]{1,10}) and (-?[0-9]{1,10})[.!]?$", RegexOption.IGNORE_CASE)
            .matchEntire(command)?.let { return run(Operation.RANDOM_INTEGERS, "", "count" to (it.groupValues[1].toIntOrNull() ?: 1), "min" to it.groupValues[2].toLong(), "max" to it.groupValues[3].toLong()) }
        Regex("^(?:generate|create|give me) (?:a )?(?:secure |random )?([0-9]{1,3})[ -]character password[.!]?$", RegexOption.IGNORE_CASE)
            .matchEntire(command)?.let { return run(Operation.RANDOM_PASSWORD, "", "length" to it.groupValues[1].toInt()) }
        Regex("^(?:generate|create|give me) (?:a )?(?:secure |random )?password (?:of )?([0-9]{1,3}) characters[.!]?$", RegexOption.IGNORE_CASE)
            .matchEntire(command)?.let { return run(Operation.RANDOM_PASSWORD, "", "length" to it.groupValues[1].toInt()) }
        Regex("^(?:generate|create|give me) (?:a |([0-9]{1,3}) )?(?:random )?uuids?[.!]?$", RegexOption.IGNORE_CASE)
            .matchEntire(command)?.let { return run(Operation.RANDOM_UUID, "", "count" to (it.groupValues[1].toIntOrNull() ?: 1)) }
        Regex("^convert ([-+a-z0-9]+) from base ([0-9]{1,2}) to base ([0-9]{1,2})[.!]?$", RegexOption.IGNORE_CASE)
            .matchEntire(command)?.let { return run(Operation.NUMBER_BASE, it.groupValues[1], "from" to it.groupValues[2].toInt(), "to" to it.groupValues[3].toInt()) }
        return Decision.None
    }

    fun execute(context: Context, request: Request): Result {
        if (!LocalUtilitySettings.enabled(context)) return failure(request.operation, "Local utilities are off. Enable Local utilities (preview) in Settings → AI tools.")
        return try {
            require(request.input.length <= MAX_INPUT && request.options.toString().length <= MAX_INPUT) { "Use at most $MAX_INPUT characters for one local utility request." }
            require(request.options.keys().asSequence().all { it in request.operation.options }) { "Unsupported option for ${request.operation.id}." }
            val value = calculate(request)
            require(value.toString().length <= MAX_OUTPUT) { "The result is too large. Use a smaller input." }
            val display = if (value.has("text")) value.getString("text") else value.toString(2)
            require(display.length <= MAX_OUTPUT) { "The result is too large. Use a smaller input." }
            Result(true, JSONObject().put("operation", request.operation.id).put("local", true).put("success", true).put("result", value),
                "Processed on this device · ${request.operation.id}\n\n$display")
        } catch (error: Exception) { failure(request.operation, error.message ?: "This input could not be processed.") }
    }

    private fun failure(operation: Operation, message: String) = Result(false,
        JSONObject().put("operation", operation.id).put("local", true).put("success", false).put("error", message),
        "Local utility: $message")
    private fun text(value: String) = JSONObject().put("text", value)
    private fun unquote(value: String): String = if (value.length >= 2 &&
        (value.first() == '"' && value.last() == '"' || value.first() == '“' && value.last() == '”')) value.substring(1, value.length - 1) else value
    private fun lines(value: String): List<String> = value.replace("\r\n", "\n").replace('\r', '\n').split('\n').also {
        require(it.size <= MAX_ITEMS) { "Use at most $MAX_ITEMS lines." }
    }
    private fun string(options: JSONObject, key: String, fallback: String? = null): String {
        if (!options.has(key) && fallback != null) return fallback
        require(options.opt(key) is String) { "$key must be text." }
        return options.getString(key)
    }
    private fun boolean(options: JSONObject, key: String, fallback: Boolean = false): Boolean {
        if (!options.has(key)) return fallback
        require(options.get(key) is Boolean) { "$key must be true or false." }
        return options.getBoolean(key)
    }
    private fun integer(options: JSONObject, key: String, fallback: Long? = null, range: LongRange): Long {
        if (!options.has(key) && fallback != null) return fallback.also { require(it in range) }
        val value = options.opt(key)
        require(value is Number) { "$key must be an integer." }
        val decimal = value.toString().toBigDecimalOrNull()
        val parsed = try { decimal?.longValueExact() } catch (_: ArithmeticException) { null }
        require(parsed != null && parsed in range) { "$key must be an integer from ${range.first} to ${range.last}." }
        return parsed
    }
    private fun amount(options: JSONObject, fallback: Double = 50.0): Double {
        if (!options.has("amount")) return fallback
        require(options.get("amount") is Number) { "amount must be a number from 0 to 100." }
        return options.getDouble("amount").also { require(it.isFinite() && it in 0.0..100.0) { "amount must be from 0 to 100." } }
    }
    private fun numbers(value: String): List<BigDecimal> {
        val parts = value.trim().split(Regex("[,;\\s]+"))
        require(parts.size in 1..MAX_ITEMS && parts.none(String::isBlank)) { "Supply 1 to $MAX_ITEMS numbers separated by commas or whitespace." }
        return parts.map { part ->
            require(part.length <= 128 && Regex("[-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]{1,3})?").matches(part)) { "Invalid number. Use decimal numbers separated by commas or whitespace." }
            val number = part.toBigDecimal()
            require(abs(number.toDouble()) <= 1e150 && number.toDouble().isFinite() && abs(number.scale()) <= 1_000) { "Numbers must have magnitude at most 1e150." }
            number
        }
    }
    private fun plain(value: BigDecimal) = value.stripTrailingZeros().toPlainString()

    private fun calculate(request: Request): JSONObject {
        val (operation, input, options) = request
        fun mapped(transform: (String) -> String) = text(lines(input).joinToString("\n", transform = transform))
        fun key(value: String) = if (boolean(options, "caseSensitive")) value else value.lowercase(Locale.ROOT)
        return when (operation) {
            Operation.TEXT_STATS -> {
                val words = BreakIterator.getWordInstance(Locale.ROOT).apply { setText(input) }
                var count = 0; var start = words.first(); var end = words.next()
                while (end != BreakIterator.DONE) {
                    if (input.substring(start, end).codePoints().anyMatch(Character::isLetterOrDigit)) count++
                    start = end; end = words.next()
                }
                JSONObject().put("words", count).put("characters", input.codePointCount(0, input.length))
                    .put("charactersWithoutWhitespace", input.codePoints().filter { !Character.isWhitespace(it) }.count())
                    .put("lines", if (input.isEmpty()) 0 else lines(input).size)
                    .put("utf8Bytes", input.toByteArray(StandardCharsets.UTF_8).size)
            }
            Operation.UPPERCASE -> text(input.uppercase(Locale.ROOT))
            Operation.LOWERCASE -> text(input.lowercase(Locale.ROOT))
            Operation.TITLECASE -> text(titleCase(input))
            Operation.SENTENCE_CASE -> text(sentenceCase(input))
            Operation.SWAPCASE -> text(buildString { input.codePoints().forEach { code -> appendCodePoint(when {
                Character.isUpperCase(code) -> Character.toLowerCase(code)
                Character.isLowerCase(code) -> Character.toUpperCase(code)
                else -> code
            }) } })
            Operation.REVERSE_TEXT -> text(input.codePoints().toArray().reversed().let { codes -> buildString { codes.forEach { appendCodePoint(it) } } })
            Operation.TRIM_LINES -> mapped(String::trim)
            Operation.COLLAPSE_WHITESPACE -> text(input.replace(Regex("[\\s\\p{Z}]+"), " ").trim())
            Operation.REMOVE_EMPTY_LINES -> text(lines(input).filter(String::isNotBlank).joinToString("\n"))
            Operation.SORT_LINES, Operation.NATURAL_SORT_LINES, Operation.NUMERIC_SORT_LINES -> {
                val source = lines(input)
                val comparator = when (operation) {
                    Operation.NATURAL_SORT_LINES -> Comparator<String> { a, b -> naturalCompare(key(a), key(b)) }
                    Operation.NUMERIC_SORT_LINES -> {
                        val values = source.associateWith { line -> numbers(line).also { require(it.size == 1) { "Use one number per line." } }.single() }
                        Comparator { a, b -> values.getValue(a).compareTo(values.getValue(b)) }
                    }
                    else -> compareBy { key(it) }
                }
                text(source.sortedWith(if (boolean(options, "descending")) comparator.reversed() else comparator).joinToString("\n"))
            }
            Operation.REVERSE_LINES -> text(lines(input).reversed().joinToString("\n"))
            Operation.SHUFFLE_LINES -> text(shuffle(lines(input)).joinToString("\n"))
            Operation.UNIQUE_LINES -> text(lines(input).distinctBy(::key).joinToString("\n"))
            Operation.DUPLICATE_LINES -> {
                val source = lines(input); val counts = source.groupingBy(::key).eachCount()
                text(source.distinctBy(::key).filter { counts.getValue(key(it)) > 1 }.joinToString("\n"))
            }
            Operation.NUMBER_LINES -> {
                val start = integer(options, "start", 1L, -1_000_000L..1_000_000L)
                text(lines(input).mapIndexed { index, value -> "${start + index}. $value" }.joinToString("\n"))
            }
            Operation.PREFIX_LINES, Operation.SUFFIX_LINES -> {
                val addition = string(options, if (operation == Operation.PREFIX_LINES) "prefix" else "suffix")
                val source = lines(input)
                require(input.length.toLong() + source.size.toLong() * addition.length <= MAX_OUTPUT) { "The result is too large. Use a shorter prefix or suffix." }
                text(source.joinToString("\n") { if (operation == Operation.PREFIX_LINES) addition + it else it + addition })
            }
            Operation.JOIN_LINES -> {
                val source = lines(input); val separator = string(options, "separator", ", ")
                require(source.sumOf { it.length.toLong() } + (source.size - 1L) * separator.length <= MAX_OUTPUT) { "The result is too large. Use a shorter separator." }
                text(source.joinToString(separator))
            }
            Operation.SPLIT_TEXT -> {
                val delimiter = string(options, "separator").also { require(it.isNotEmpty()) { "separator must not be empty." } }
                val parts = input.split(delimiter).also { require(it.size <= MAX_ITEMS) { "The split would exceed $MAX_ITEMS lines." } }
                text(parts.joinToString("\n"))
            }
            Operation.REPLACE_TEXT, Operation.COUNT_OCCURRENCES -> {
                val find = string(options, "find").also { require(it.isNotEmpty()) { "find must not be empty." } }
                val ignoreCase = !boolean(options, "caseSensitive")
                var count = 0; var offset = 0
                while (offset <= input.length - find.length) {
                    val index = input.indexOf(find, offset, ignoreCase); if (index < 0) break
                    count++; offset = index + find.length
                }
                if (operation == Operation.REPLACE_TEXT) {
                    val replacement = string(options, "replacement")
                    require(input.length.toLong() + count.toLong() * (replacement.length - find.length) <= MAX_OUTPUT) { "The replacement result is too large. Use a smaller input or replacement." }
                    text(input.replace(find, replacement, ignoreCase))
                } else JSONObject().put("count", count).put("overlapping", false)
            }
            Operation.COMPARE_LINES -> {
                val first = lines(input).distinctBy(::key); val second = lines(string(options, "other")).distinctBy(::key)
                val firstKeys = first.map(::key).toSet(); val secondKeys = second.map(::key).toSet()
                JSONObject().put("common", JSONArray(first.filter { key(it) in secondKeys }))
                    .put("onlyFirst", JSONArray(first.filter { key(it) !in secondKeys }))
                    .put("onlySecond", JSONArray(second.filter { key(it) !in firstKeys }))
            }
            Operation.BASE64_ENCODE -> text(Base64.getEncoder().encodeToString(input.toByteArray(StandardCharsets.UTF_8)))
            Operation.BASE64_DECODE -> {
                val decoded = Base64.getDecoder().decode(input.filterNot(Char::isWhitespace))
                val value = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(decoded)).toString()
                text(value)
            }
            Operation.URL_ENCODE -> text(URLEncoder.encode(input, "UTF-8").replace("+", "%20"))
            Operation.URL_DECODE -> text(decodeUrl(input))
            Operation.JSON_FORMAT, Operation.JSON_MINIFY, Operation.JSON_VALIDATE -> {
                validateJson(input)
                if (operation == Operation.JSON_VALIDATE) JSONObject().put("valid", true)
                else {
                    val parsed = JsonParser.parseString(input)
                    text(if (operation == Operation.JSON_MINIFY) parsed.toString() else GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(parsed))
                }
            }
            Operation.HASH -> {
                val supplied = string(options, "algorithm", "SHA-256").uppercase(Locale.ROOT).replace("-", "")
                val algorithm = mapOf("MD5" to "MD5", "SHA1" to "SHA-1", "SHA256" to "SHA-256", "SHA512" to "SHA-512")[supplied]
                    ?: throw IllegalArgumentException("Choose MD5, SHA-1, SHA-256 or SHA-512.")
                val digest = MessageDigest.getInstance(algorithm).digest(input.toByteArray(StandardCharsets.UTF_8))
                JSONObject().put("algorithm", algorithm).put("encoding", "UTF-8").put("hash", digest.joinToString("") { "%02x".format(it.toInt() and 255) })
            }
            Operation.STATISTICS -> statistics(numbers(input))
            Operation.SORT_NUMBERS -> text(numbers(input).let { if (boolean(options, "descending")) it.sortedDescending() else it.sorted() }.joinToString(", ", transform = ::plain))
            Operation.NUMBER_BASE -> {
                require(input.length in 1..512) { "Use an integer up to 512 digits." }
                val from = integer(options, "from", range = 2L..36L).toInt(); val to = integer(options, "to", range = 2L..36L).toInt()
                text(input.trim().toBigInteger(from).toString(to).uppercase(Locale.ROOT))
            }
            Operation.GCD_LCM -> {
                val values = numbers(input).map { it.toBigIntegerExact().abs() }
                require(values.all { it.bitLength() <= 256 }) { "Use integers up to 256 bits." }
                val gcd = values.reduce { a, b -> a.gcd(b) }
                var lcm = values.first()
                for (value in values.drop(1)) { lcm = if (value.signum() == 0 || lcm.signum() == 0) java.math.BigInteger.ZERO else lcm.divide(lcm.gcd(value)).multiply(value)
                    require(lcm.bitLength() <= 4_096) { "The least common multiple is too large." } }
                JSONObject().put("gcd", gcd.toString()).put("lcm", lcm.toString())
            }
            Operation.PRIME_FACTORS -> {
                var number = input.trim().toLongOrNull() ?: throw IllegalArgumentException("Use an integer from 2 to 1,000,000,000,000.")
                require(number in 2L..1_000_000_000_000L) { "Use an integer from 2 to 1,000,000,000,000." }
                val factors = mutableListOf<Long>(); var divisor = 2L
                while (divisor <= number / divisor) {
                    while (number % divisor == 0L) { factors.add(divisor); number /= divisor }
                    divisor = if (divisor == 2L) 3L else divisor + 2L
                }
                if (number > 1) factors.add(number)
                JSONObject().put("factors", JSONArray(factors)).put("prime", factors.size == 1)
            }
            Operation.DATE_ADD -> {
                val date = date(input); val days = integer(options, "days", range = -1_000_000L..1_000_000L)
                val result = date.plusDays(days)
                require(result.year in 1..9999) { "The resulting date must be between years 0001 and 9999." }
                JSONObject().put("date", result.toString()).put("dayOfWeek", result.dayOfWeek.toString()).put("daysAdded", days)
            }
            Operation.DATE_DIFFERENCE -> JSONObject().put("days", ChronoUnit.DAYS.between(date(input), date(string(options, "end"))))
                .put("convention", "Signed elapsed calendar days; start date is excluded.")
            Operation.COLOR_CONVERT -> colorResult(color(input))
            Operation.COLOR_COMPLEMENT -> {
                val rgb = color(input); val hsl = hsl(rgb)
                colorResult(fromHsl((hsl[0] + 180.0) % 360.0, hsl[1], hsl[2]))
            }
            Operation.COLOR_LIGHTEN, Operation.COLOR_DARKEN -> {
                val rgb = color(input); val other = if (operation == Operation.COLOR_LIGHTEN) intArrayOf(255, 255, 255) else intArrayOf(0, 0, 0)
                colorResult(blend(rgb, other, amount(options) / 100.0))
            }
            Operation.COLOR_BLEND -> colorResult(blend(color(input), color(string(options, "other")), amount(options) / 100.0))
            Operation.COLOR_CONTRAST -> {
                val first = luminance(color(input)); val second = luminance(color(string(options, "other")))
                val ratio = (max(first, second) + .05) / (min(first, second) + .05)
                JSONObject().put("ratio", ratio).put("normalTextAA", ratio >= 4.5).put("normalTextAAA", ratio >= 7.0)
                    .put("largeTextAA", ratio >= 3.0).put("largeTextAAA", ratio >= 4.5)
            }
            Operation.RANDOM_INTEGERS -> {
                val low = integer(options, "min", range = -1_000_000_000L..1_000_000_000L).toInt()
                val high = integer(options, "max", range = -1_000_000_000L..1_000_000_000L).toInt()
                require(high >= low) { "max must be at least min." }
                val count = integer(options, "count", 1L, 1L..1_000L).toInt()
                JSONObject().put("values", JSONArray(List(count) { low + random.nextInt(high - low + 1) })).put("inclusive", true)
            }
            Operation.RANDOM_PASSWORD -> {
                val length = integer(options, "length", 20L, 8L..256L).toInt()
                val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#%+-_="
                text(buildString { repeat(length) { append(alphabet[random.nextInt(alphabet.length)]) } })
            }
            Operation.RANDOM_GAUSSIAN -> {
                fun numeric(key: String, fallback: Double): Double {
                    if (!options.has(key)) return fallback
                    require(options.get(key) is Number) { "$key must be a number." }
                    return options.getDouble(key).also { require(it.isFinite() && abs(it) <= 1e12) { "$key must be finite with magnitude at most 1e12." } }
                }
                val mean = numeric("mean", 0.0); val deviation = numeric("deviation", 1.0)
                require(deviation > 0) { "deviation must be positive." }
                val count = integer(options, "count", 1L, 1L..1_000L).toInt()
                JSONObject().put("values", JSONArray(List(count) { mean + deviation * random.nextGaussian() }))
                    .put("mean", mean).put("standardDeviation", deviation)
            }
            Operation.RANDOM_STRING -> {
                val length = integer(options, "length", 20L, 1L..4_096L).toInt()
                val alphabet = string(options, "alphabet", "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789")
                require(alphabet.length in 2..256 && alphabet.none { Character.isSurrogate(it) || it.isISOControl() }) { "Use an alphabet of 2 to 256 non-control BMP characters." }
                val symbols = alphabet.toSet().toList()
                require(symbols.size >= 2) { "The alphabet needs at least two distinct characters." }
                text(buildString { repeat(length) { append(symbols[random.nextInt(symbols.size)]) } })
            }
            Operation.RANDOM_COLOR -> text(List(integer(options, "count", 1L, 1L..100L).toInt()) {
                "#" + random.nextInt(0x1000000).toString(16).padStart(6, '0').uppercase(Locale.ROOT)
            }.joinToString("\n"))
            Operation.RANDOM_UUID -> text(List(integer(options, "count", 1L, 1L..100L).toInt()) { UUID.randomUUID().toString() }.joinToString("\n"))
            Operation.PICK_RANDOM -> {
                val source = lines(input).filter(String::isNotBlank)
                val count = integer(options, "count", 1L, 1L..MAX_ITEMS.toLong()).toInt()
                require(count <= source.size) { "Choose no more items than the nonempty input lines." }
                text(shuffle(source).take(count).joinToString("\n"))
            }
        }
    }

    private fun date(value: String): LocalDate {
        require(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(value) && !value.startsWith("0000")) { "Use a valid ISO date: YYYY-MM-DD, years 0001 to 9999." }
        return LocalDate.parse(value)
    }
    private fun titleCase(value: String): String {
        val lower = value.lowercase(Locale.ROOT); val words = BreakIterator.getWordInstance(Locale.ROOT).apply { setText(lower) }
        val result = StringBuilder(lower); var start = words.first(); var end = words.next()
        // Reverse offsets keep Unicode length changes from affecting later word boundaries.
        val boundaries = mutableListOf<Pair<Int, Int>>()
        while (end != BreakIterator.DONE) { boundaries.add(start to end); start = end; end = words.next() }
        for ((begin, limit) in boundaries.asReversed()) {
            val code = lower.codePointAt(begin)
            if (Character.isLetterOrDigit(code)) {
                val width = Character.charCount(code)
                result.replace(begin, min(begin + width, limit), String(Character.toChars(code)).uppercase(Locale.ROOT))
            }
        }
        return result.toString()
    }
    private fun sentenceCase(value: String): String {
        var first = true
        return buildString { value.lowercase(Locale.ROOT).codePoints().forEach { code ->
            if (first && Character.isLetter(code)) { append(String(Character.toChars(code)).uppercase(Locale.ROOT)); first = false }
            else appendCodePoint(code)
            if (code in intArrayOf('.'.code, '!'.code, '?'.code, '\n'.code)) first = true
        } }
    }
    private fun naturalCompare(first: String, second: String): Int {
        val chunks = Regex("[0-9]+|[^0-9]+")
        val a = chunks.findAll(first).map { it.value }.toList(); val b = chunks.findAll(second).map { it.value }.toList()
        for (index in 0 until min(a.size, b.size)) {
            val x = a[index]; val y = b[index]
            val comparison = if (x[0].isDigit() && y[0].isDigit()) {
                val nx = x.trimStart('0').ifEmpty { "0" }; val ny = y.trimStart('0').ifEmpty { "0" }
                nx.length.compareTo(ny.length).takeIf { it != 0 } ?: nx.compareTo(ny).takeIf { it != 0 } ?: x.length.compareTo(y.length)
            } else x.compareTo(y)
            if (comparison != 0) return comparison
        }
        return a.size.compareTo(b.size)
    }
    private fun <T> shuffle(source: List<T>): List<T> = source.toMutableList().apply {
        for (index in lastIndex downTo 1) { val other = random.nextInt(index + 1); val value = this[index]; this[index] = this[other]; this[other] = value }
    }
    private fun statistics(values: List<BigDecimal>): JSONObject {
        val sorted = values.sorted(); val count = values.size
        val sum = values.fold(BigDecimal.ZERO, BigDecimal::add); val mean = sum.divide(count.toBigDecimal(), MathContext(160))
        val median = if (count % 2 == 1) sorted[count / 2] else sorted[count / 2 - 1].add(sorted[count / 2]).divide(BigDecimal(2), decimalContext)
        val frequencies = sorted.groupingBy(::plain).eachCount(); val maxFrequency = frequencies.values.max()
        // Center first using exact decimal subtraction, so nearby large integers do not
        // collapse to the same Double before their variance is measured.
        val origin = sorted.first()
        val offsets = values.map { it.subtract(origin) }
        val offsetMean = offsets.fold(BigDecimal.ZERO, BigDecimal::add).divide(count.toBigDecimal(), decimalContext)
        val squareSum = offsets.fold(BigDecimal.ZERO) { total, value ->
            val difference = value.subtract(offsetMean)
            total.add(difference.multiply(difference, decimalContext), decimalContext)
        }
        val populationVariance = squareSum.divide(count.toBigDecimal(), decimalContext)
        val sampleVariance = if (count > 1) squareSum.divide((count - 1).toBigDecimal(), decimalContext) else null
        return JSONObject().put("count", count).put("sum", plain(sum)).put("min", plain(sorted.first())).put("max", plain(sorted.last()))
            .put("range", plain(sorted.last().subtract(sorted.first()))).put("mean", plain(mean)).put("median", plain(median))
            .put("modes", JSONArray(if (maxFrequency > 1) frequencies.filterValues { it == maxFrequency }.keys.toList() else emptyList<String>()))
            .put("populationVariance", plain(populationVariance)).put("populationStandardDeviation", sqrt(populationVariance.toDouble()))
            .put("sampleVariance", sampleVariance?.let(::plain) ?: JSONObject.NULL)
            .put("sampleStandardDeviation", sampleVariance?.let { sqrt(it.toDouble()) } ?: JSONObject.NULL)
    }
    private fun validateJson(value: String) {
        require(value.isNotBlank() && value.length <= MAX_INPUT) { "Supply JSON up to $MAX_INPUT characters." }
        JsonReader(StringReader(value)).use { reader ->
            reader.isLenient = false
            fun read(depth: Int) {
                require(depth <= 48) { "JSON nesting may not exceed 48 levels." }
                when (reader.peek()) {
                    JsonToken.BEGIN_ARRAY -> { reader.beginArray(); while (reader.hasNext()) read(depth + 1); reader.endArray() }
                    JsonToken.BEGIN_OBJECT -> {
                        reader.beginObject(); val names = mutableSetOf<String>()
                        while (reader.hasNext()) {
                            require(names.add(reader.nextName())) { "Duplicate JSON object names are ambiguous. Use each name once." }
                            read(depth + 1)
                        }
                        reader.endObject()
                    }
                    JsonToken.STRING, JsonToken.NUMBER -> reader.nextString()
                    JsonToken.BOOLEAN -> reader.nextBoolean()
                    JsonToken.NULL -> reader.nextNull()
                    else -> throw IllegalArgumentException("Supply one valid JSON value.")
                }
            }
            read(0)
            require(reader.peek() == JsonToken.END_DOCUMENT) { "Supply exactly one JSON value." }
        }
    }
    /** RFC 3986 percent decoding; '+' remains '+', and malformed UTF-8 is rejected. */
    private fun decodeUrl(value: String): String {
        val bytes = ByteArrayOutputStream(value.length); var index = 0
        while (index < value.length) {
            if (value[index] == '%') {
                require(index + 2 < value.length) { "Incomplete URL percent escape." }
                val escape = value.substring(index + 1, index + 3)
                require(escape.all { it.digitToIntOrNull(16) != null }) { "Invalid URL percent escape." }
                val byte = escape.toIntOrNull(16)
                require(byte != null) { "Invalid URL percent escape." }
                bytes.write(byte); index += 3
            } else {
                val code = value.codePointAt(index)
                bytes.write(String(Character.toChars(code)).toByteArray(StandardCharsets.UTF_8))
                index += Character.charCount(code)
            }
        }
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
    }
    private fun color(value: String): IntArray {
        val supplied = value.trim().removePrefix("#")
        require(Regex("(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6})").matches(supplied)) { "Use an opaque hex color such as #3A7 or #33AA77." }
        val hex = if (supplied.length == 3) supplied.flatMap { listOf(it, it) }.joinToString("") else supplied
        return IntArray(3) { hex.substring(it * 2, it * 2 + 2).toInt(16) }
    }
    private fun hsl(rgb: IntArray): DoubleArray {
        val (r, g, b) = rgb.map { it / 255.0 }; val high = max(r, max(g, b)); val low = min(r, min(g, b))
        val delta = high - low; val light = (high + low) / 2
        val hue = if (delta == 0.0) 0.0 else (when (high) { r -> (g - b) / delta + if (g < b) 6 else 0; g -> (b - r) / delta + 2; else -> (r - g) / delta + 4 }) * 60
        return doubleArrayOf(hue, if (delta == 0.0) 0.0 else delta / (1 - abs(2 * light - 1)), light)
    }
    private fun fromHsl(hue: Double, saturation: Double, light: Double): IntArray {
        val chroma = (1 - abs(2 * light - 1)) * saturation; val x = chroma * (1 - abs((hue / 60) % 2 - 1)); val m = light - chroma / 2
        val values = when { hue < 60 -> doubleArrayOf(chroma, x, 0.0); hue < 120 -> doubleArrayOf(x, chroma, 0.0)
            hue < 180 -> doubleArrayOf(0.0, chroma, x); hue < 240 -> doubleArrayOf(0.0, x, chroma)
            hue < 300 -> doubleArrayOf(x, 0.0, chroma); else -> doubleArrayOf(chroma, 0.0, x) }
        return IntArray(3) { ((values[it] + m) * 255).roundToInt().coerceIn(0, 255) }
    }
    private fun blend(first: IntArray, second: IntArray, amount: Double) = IntArray(3) { (first[it] * (1 - amount) + second[it] * amount).roundToInt() }
    private fun luminance(rgb: IntArray): Double = rgb.map { value -> (value / 255.0).let { if (it <= .04045) it / 12.92 else ((it + .055) / 1.055).pow(2.4) } }
        .let { it[0] * .2126 + it[1] * .7152 + it[2] * .0722 }
    private fun colorResult(rgb: IntArray): JSONObject {
        val (hue, saturation, light) = hsl(rgb); val channels = rgb.map { it / 255.0 }; val black = 1 - channels.max()
        val cmyk = if (black == 1.0) listOf(0.0, 0.0, 0.0, 100.0) else channels.map { (1 - it - black) / (1 - black) * 100 } + black * 100
        return JSONObject().put("hex", "#" + rgb.joinToString("") { "%02X".format(it) })
            .put("rgb", JSONArray(rgb.toList())).put("hsl", JSONArray(listOf(hue, saturation * 100, light * 100)))
            .put("cmyk", JSONArray(cmyk)).put("relativeLuminance", luminance(rgb))
    }
}
