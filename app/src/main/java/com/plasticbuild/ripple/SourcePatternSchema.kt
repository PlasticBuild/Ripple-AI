package com.plasticbuild.ripple

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale

internal data class SourcePatternRule(val provider: String, val selector: String, val kind: String)
internal data class SourcePatternManifest(val version: Long, val rules: List<SourcePatternRule>) {
    fun json(): JSONObject = JSONObject().put("schema", 1).put("version", version).put("rules",
        JSONArray().also { array -> rules.forEach { rule -> array.put(JSONObject()
            .put("provider", rule.provider).put("selector", rule.selector).put("kind", rule.kind)) } })
}

/** Downloaded data cannot supply code, origins, geometry, markers or actions. */
internal object SourcePatternSchema {
    const val MAX_BYTES = 64 * 1024
    const val MAX_RULES = 24
    const val MAX_SELECTOR = 64
    private val selector = Regex("[.#][A-Za-z][A-Za-z0-9_-]{1,62}")
    private val forbidden = setOf("html", "body", "main", "root", "app", "all", "container", "wrapper", "header", "banner",
        "content", "contents", "search", "result", "results", "rso", "tab", "tabs", "tablist", "hdtb", "topnav",
        "form", "input", "textarea", "select", "iframe", "captcha", "challenge", "dialog", "editor", "composer",
        "submit", "send", "login", "signin", "account", "accounts", "auth", "consent")

    fun validSelector(value: String): Boolean {
        if (value.length > MAX_SELECTOR || !selector.matches(value)) return false
        val name = value.substring(1).lowercase(Locale.ROOT)
        return name.split('-', '_').none { it in forbidden } && name !in setOf("b_results", "b_content", "b_header", "top_nav")
    }

    fun parse(bytes: ByteArray, previousVersion: Long = 0): SourcePatternManifest {
        require(bytes.size in 1..MAX_BYTES) { "Pattern manifest is empty or too large" }
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        var depth = 0; var quoted = false; var escaped = false
        text.forEach { character ->
            if (quoted) {
                if (escaped) escaped = false else if (character == '\\') escaped = true else if (character == '"') quoted = false
            } else when (character) {
                '"' -> quoted = true
                '{', '[' -> { depth++; require(depth <= 8) { "Pattern manifest is too deeply nested" } }
                '}', ']' -> { depth--; require(depth >= 0) { "Invalid pattern manifest" } }
            }
        }
        require(!quoted && depth == 0) { "Incomplete pattern manifest" }
        val tokener = JSONTokener(text)
        val json = tokener.nextValue() as? JSONObject ?: throw IllegalArgumentException("Pattern manifest must be an object")
        require(tokener.nextClean() == '\u0000') { "Pattern manifest has trailing content" }
        require(keys(json) == setOf("schema", "version", "rules")) { "Unsupported pattern manifest fields" }
        require(integer(json.opt("schema")) == 1L) { "Unsupported pattern schema" }
        val version = integer(json.opt("version")) ?: throw IllegalArgumentException("Pattern version must be an integer")
        require(version > previousVersion && version > 0) { "Pattern version must increase" }
        val array = json.opt("rules") as? JSONArray ?: throw IllegalArgumentException("Pattern rules must be an array")
        require(array.length() <= MAX_RULES) { "Too many pattern rules" }
        val rules = (0 until array.length()).map { index ->
            val rule = array.opt(index) as? JSONObject ?: throw IllegalArgumentException("Pattern rule must be an object")
            require(keys(rule) == setOf("provider", "selector", "kind")) { "Unsupported pattern rule fields" }
            val provider = rule.opt("provider") as? String
            val name = rule.opt("selector") as? String
            val kind = rule.opt("kind") as? String
            require(provider in setOf("google", "bing")) { "Unsupported pattern provider" }
            require(kind in setOf("logo", "menu")) { "Unsupported pattern kind" }
            require(name != null && validSelector(name)) { "Unsafe pattern selector" }
            SourcePatternRule(requireNotNull(provider), requireNotNull(name), requireNotNull(kind))
        }
        require(rules.map { it.provider to it.selector }.distinct().size == rules.size) { "Duplicate pattern selector" }
        return SourcePatternManifest(version, rules)
    }

    internal fun integer(value: Any?): Long? = when (value) { is Int -> value.toLong(); is Long -> value; else -> null }
    internal fun keys(value: JSONObject): Set<String> = value.keys().asSequence().toSet()
}
