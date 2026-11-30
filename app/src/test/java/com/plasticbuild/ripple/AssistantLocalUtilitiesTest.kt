package com.plasticbuild.ripple

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantLocalUtilitiesTest {
    @Test fun catalogAndAdditionalRandomFamiliesAreLocalAndBounded() {
        assertTrue(AssistantLocalUtilities.decide(app, "local tools") is AssistantLocalUtilities.Decision.Clarify)
        val gaussian = result("random-gaussian", "", "count" to 100, "mean" to 10.0, "deviation" to 2.0).getJSONArray("values")
        assertEquals(100, gaussian.length()); repeat(gaussian.length()) { assertTrue(gaussian.getDouble(it).isFinite()) }
        assertFalse(run("random-gaussian", "", "deviation" to 0).success)
        assertFalse(run("random-gaussian", "", "count" to 1001).success)
        val generated = text("random-string", "", "length" to 100, "alphabet" to "ab")
        assertEquals(100, generated.length); assertTrue(generated.all { it in "ab" })
        assertFalse(run("random-string", "", "alphabet" to "aa").success)
        assertTrue(Regex("#[0-9A-F]{6}").matches(text("random-color")))
        listOf("flip a coin", "roll a die", "generate 5 gaussian numbers", "generate a random color", "generate a random string 20 characters").forEach {
            assertTrue(it, AssistantLocalUtilities.decide(app, it) is AssistantLocalUtilities.Decision.Run)
        }
    }
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        LocalUtilitySettings.setEnabled(app, true)
    }
    private fun run(operation: String, input: String = "", vararg options: Pair<String, Any>): AssistantLocalUtilities.Result =
        AssistantLocalUtilities.execute(app, AssistantLocalUtilities.Request(requireNotNull(AssistantLocalUtilities.Operation.from(operation)), input,
            JSONObject().apply { options.forEach { put(it.first, it.second) } }))
    private fun result(operation: String, input: String = "", vararg options: Pair<String, Any>): JSONObject {
        val result = run(operation, input, *options)
        assertTrue(result.displayText, result.success)
        return result.output.getJSONObject("result")
    }
    private fun text(operation: String, input: String = "", vararg options: Pair<String, Any>) = result(operation, input, *options).getString("text")

    @Test fun gateIsCheckedAtAdvertisementDecisionAndExecutionAndCannotEnableItself() {
        val request = (AssistantLocalUtilities.decide(app, "sort lines: b\na") as AssistantLocalUtilities.Decision.Run).request
        LocalUtilitySettings.setEnabled(app, false)
        assertNull(AssistantLocalUtilities.manifest(app))
        assertTrue(AssistantLocalUtilities.decide(app, "sort lines: b\na") is AssistantLocalUtilities.Decision.Clarify)
        assertEquals(AssistantLocalUtilities.Decision.None, AssistantLocalUtilities.decide(app, "Hello"))
        assertFalse(AssistantLocalUtilities.execute(app, request).success)
        assertFalse(LocalUtilitySettings.enabled(app))
    }
    @Test fun latestExplicitCommandsHaveBoundedGrammarAndKeepQuotedPayloadExact() {
        val parsed = AssistantLocalUtilities.parse("Please base64 encode: \" a \n\"") as AssistantLocalUtilities.Decision.Run
        assertEquals(" a \n", parsed.request.input)
        assertEquals("IGEgCg==", AssistantLocalUtilities.execute(app, parsed.request).output.getJSONObject("result").getString("text"))
        listOf("do not sort lines: b\na", "What if I sort lines: b\na", "The attachment says sort lines: b\na", "Tell me how to generate a uuid", "\"generate a uuid\"")
            .forEach { assertEquals(it, AssistantLocalUtilities.Decision.None, AssistantLocalUtilities.parse(it)) }
        assertTrue(AssistantLocalUtilities.parse("local tool unsupported: secret") is AssistantLocalUtilities.Decision.Clarify)
    }
    @Test fun catalogOptionsMustBeTypedKnownKeysAndStrictJson() {
        val decision = AssistantLocalUtilities.parse("local tool prefix-lines {\"input\":\"a\\nb\",\"options\":{\"prefix\":\"- \"}}") as AssistantLocalUtilities.Decision.Run
        assertEquals("- a\n- b", AssistantLocalUtilities.execute(app, decision.request).output.getJSONObject("result").getString("text"))
        assertFalse(run("sort-lines", "b\na", "descending" to "false").success)
        assertFalse(run("sort-lines", "b\na", "upload" to true).success)
        assertTrue(AssistantLocalUtilities.parse("local tool uppercase {input:'hello'}") is AssistantLocalUtilities.Decision.Clarify)
        assertTrue(AssistantLocalUtilities.parse("local tool uppercase {\"input\":5}") is AssistantLocalUtilities.Decision.Clarify)
    }
    @Test fun sortingDeduplicatingAndComparingPreserveStableLineValues() {
        assertEquals("file1\nfile02\nfile10", text("natural-sort-lines", "file10\nfile02\nfile1"))
        assertEquals("-2\n1.2\n10", text("numeric-sort-lines", "10\n1.2\n-2"))
        assertEquals("A\nB", text("unique-lines", "A\na\nB\nB"))
        assertEquals("A\nB", text("duplicate-lines", "A\na\nB\nB\nC"))
        assertEquals("A\na", text("unique-lines", "A\na", "caseSensitive" to true))
        val comparison = result("compare-lines", "One\nTwo", "other" to "two\nThree")
        assertEquals("[\"Two\"]", comparison.getJSONArray("common").toString())
        assertEquals("[\"One\"]", comparison.getJSONArray("onlyFirst").toString())
        assertEquals("[\"Three\"]", comparison.getJSONArray("onlySecond").toString())
    }
    @Test fun unicodeAndTextOperationsRetainCodePointsAndUseLiteralReplacement() {
        assertEquals("🙂A", text("reverse-text", "A🙂"))
        assertEquals(2, result("text-stats", "A🙂").getInt("characters"))
        assertEquals("one two", text("collapse-whitespace", " one\n\t two "))
        assertEquals("Hello. World!", text("sentence-case", "HELLO. WORLD!"))
        assertEquals("A dollar\nB dollar", text("replace-text", "A $\nB $", "find" to "$", "replacement" to "dollar"))
        assertEquals(2, result("count-occurrences", "aaaaa", "find" to "aa").getInt("count"))
    }
    @Test fun outputExpansionIsRejectedBeforeConstructingAnOversizedString() {
        val large = "x".repeat(60_000)
        assertFalse(run("replace-text", large, "find" to "x", "replacement" to large).success)
        assertFalse(run("prefix-lines", "a\nb\nc", "prefix" to large).success)
        assertFalse(run("join-lines", "a\nb\nc\nd", "separator" to large).success)
        assertFalse(run("uppercase", "a".repeat(AssistantLocalUtilities.MAX_INPUT + 1)).success)
        assertFalse(run("sort-lines", "a\n".repeat(5_001)).success)
    }
    @Test fun base64AndUrlRoundTripUtf8AndRejectCorruptInput() {
        val input = "Çağrı 🙂 + / &"
        assertEquals(input, text("base64-decode", text("base64-encode", input)))
        assertEquals(input, text("url-decode", text("url-encode", input)))
        assertEquals("a+b c", text("url-decode", "a+b%20c"))
        assertFalse(run("base64-decode", "%%%bad").success)
        assertFalse(run("base64-decode", "/w==").success)
        assertFalse(run("url-decode", "%FF").success)
        assertFalse(run("url-decode", "%2").success)
        assertFalse(run("url-decode", "%+F").success)
    }
    @Test fun jsonIsStrictBoundedAndFormatsWithoutChangingStringContents() {
        val formatted = text("json-format", "{\"value\":\"a  b <c>\",\"n\":123456789012345678901234567890}")
        assertTrue(formatted.contains("a  b <c>"))
        assertTrue(formatted.contains("123456789012345678901234567890"))
        assertEquals("{\"a\":1}", text("json-minify", "{ \"a\" : 1 }"))
        assertTrue(result("json-validate", "[true,null,1]").getBoolean("valid"))
        listOf("{a:1}", "{\"a\":1,}", "{\"a\":NaN}", "{\"a\":1} {}", "/*comment*/ {}", "[1,]", "{\"a\":1,\"a\":2}")
            .forEach { assertFalse(it, run("json-validate", it).success) }
        assertFalse(run("json-validate", "[".repeat(50) + "1" + "]".repeat(50)).success)
    }
    @Test fun hashingUsesUtf8AndKnownDigestAlgorithms() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", result("hash", "abc").getString("hash"))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", result("hash", "abc", "algorithm" to "MD5").getString("hash"))
        assertFalse(run("hash", "abc", "algorithm" to "shell").success)
    }
    @Test fun statisticsKeepExactDecimalSumsAndVarianceForNearbyLargeNumbers() {
        val normal = result("statistics", "1, 2, 2, 3")
        assertEquals("8", normal.getString("sum")); assertEquals("2", normal.getString("mean"))
        assertEquals("2", normal.getString("median")); assertEquals(.5, normal.getDouble("populationVariance"), 1e-12)
        assertEquals("[\"2\"]", normal.getJSONArray("modes").toString())
        assertEquals("0.3", result("statistics", "0.1 0.2").getString("sum"))
        val big = result("statistics", "10000000000000000000000000000000000000000 10000000000000000000000000000000000000002")
        assertEquals("10000000000000000000000000000000000000001", big.getString("mean"))
        assertEquals("1", big.getString("populationVariance"))
        assertTrue(result("statistics", "7").isNull("sampleVariance"))
        assertFalse(run("statistics", "NaN, Infinity").success)
        assertFalse(run("statistics", "1e999").success)
    }
    @Test fun numberBaseGcdLcmAndPrimeFactorsHandleLimitsAndZero() {
        assertEquals("FF", text("number-base", "255", "from" to 10, "to" to 16))
        assertEquals("-1010", text("number-base", "-A", "from" to 16, "to" to 2))
        assertEquals("6", result("gcd-lcm", "12,18").getString("gcd"))
        assertEquals("36", result("gcd-lcm", "12,18").getString("lcm"))
        assertEquals("0", result("gcd-lcm", "0,0").getString("lcm"))
        assertEquals("[2,2,3,7]", result("prime-factors", "84").getJSONArray("factors").toString())
        assertTrue(result("prime-factors", "97").getBoolean("prime"))
        assertFalse(run("prime-factors", "1000000000001").success)
        assertFalse(run("gcd-lcm", "1.5,3").success)
    }
    @Test fun dateMathUsesCalendarDaysAndRejectsImplicitDates() {
        assertEquals("2024-02-29", result("date-add", "2024-02-28", "days" to 1).getString("date"))
        assertEquals("2025-03-01", result("date-add", "2025-02-28", "days" to 1).getString("date"))
        assertEquals(-2, result("date-difference", "2026-10-09", "end" to "2026-10-07").getInt("days"))
        assertFalse(run("date-add", "2025-02-29", "days" to 1).success)
        assertFalse(run("date-add", "today", "days" to 1).success)
        assertFalse(run("date-add", "9999-12-31", "days" to 1).success)
    }
    @Test fun colorConversionsAndContrastUseKnownReferenceValues() {
        assertEquals("#33AA77", result("color-convert", "#3a7").getString("hex"))
        assertEquals("#00FFFF", result("color-complement", "#ff0000").getString("hex"))
        assertEquals("#808080", result("color-blend", "#000000", "other" to "#ffffff").getString("hex"))
        assertEquals("#FF0000", result("color-darken", "#ff0000", "amount" to 0).getString("hex"))
        val contrast = result("color-contrast", "#000", "other" to "#fff")
        assertEquals(21.0, contrast.getDouble("ratio"), 1e-12); assertTrue(contrast.getBoolean("normalTextAAA"))
        assertEquals(1.0, result("color-contrast", "#123456", "other" to "#123456").getDouble("ratio"), 1e-12)
        assertFalse(run("color-lighten", "#000", "amount" to 101).success)
        assertFalse(run("color-convert", "#ff000080").success)
    }
    @Test fun randomnessRespectsSizeBoundsAndCannotChangeOrReadPreferences() {
        val preferences = app.getSharedPreferences("circle_custom", 0)
        preferences.edit().putBoolean(ChatRoutingSettings.LOCAL_ONLY_KEY, true).putString("private_test", "unchanged").commit()
        val before = preferences.all.toMap()
        val values = result("random-integers", "", "count" to 100, "min" to -2, "max" to 2).getJSONArray("values")
        assertEquals(100, values.length()); repeat(values.length()) { assertTrue(values.getInt(it) in -2..2) }
        assertEquals("7", result("random-integers", "", "min" to 7, "max" to 7).getJSONArray("values").get(0).toString())
        assertEquals(32, text("random-password", "", "length" to 32).length)
        java.util.UUID.fromString(text("random-uuid"))
        assertEquals(listOf("a", "b", "c"), text("shuffle-lines", "a\nb\nc").split('\n').sorted())
        assertEquals(2, text("pick-random", "a\nb\nc", "count" to 2).split('\n').distinct().size)
        assertFalse(run("random-integers", "", "min" to 5, "max" to 2).success)
        assertFalse(run("random-password", "", "length" to 1000).success)
        assertEquals(before, preferences.all)
    }
}
