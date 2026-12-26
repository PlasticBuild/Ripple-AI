package com.plasticbuild.ripple

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

/** Exercises the actual installed-only executor; the fake exposes no download or provider API. */
class AssistantTranslationEngineTest {
    private class Backend : AssistantTranslationEngine.Backend {
        var detected: String? = "en"
        var installed = setOf("tr")
        val calls = mutableListOf<String>()
        var identify: suspend () -> String? = { detected }
        var translate: suspend () -> String = { "sebze" }
        override suspend fun identify(text: String): String? { calls += "identify:$text"; return identify() }
        override suspend fun installedLanguages(): Set<String> { calls += "inventory"; return installed }
        override fun open(source: String, target: String): AssistantTranslationEngine.Session {
            calls += "open:$source:$target"
            return object : AssistantTranslationEngine.Session {
                override suspend fun translate(text: String): String { calls += "translate:$text"; return this@Backend.translate() }
                override fun close() { calls += "close" }
            }
        }
    }
    private val request = AssistantTranslationRequest("vegetable", "tr")

    @Test fun inlineTrackingCodesAndLinksStayExactAndDuplicateWordsTranslateOnce() = runBlocking<Unit> {
        val backend = Backend()
        val mixed = "vegetable 0000123456 vegetable https://example.org/A?x=12"
        val result = AssistantTranslationEngine.run(request.copy(text = mixed), backend, { true })
        assertEquals(AssistantTranslationEngine.Result.Success(
            "sebze 0000123456 sebze https://example.org/A?x=12", "en", "tr"), result)
        assertEquals(listOf("identify:vegetable vegetable", "inventory", "open:en:tr",
            "translate:vegetable", "close"), backend.calls)
    }

    @Test fun literalOnlyResultsAreCopyableWithoutLanguageCallsOrFalseAttribution() = runBlocking<Unit> {
        for (literal in listOf("AB-0123456789", "https://example.org/u?id=123", "0001 0203 0405 2222 4444 55")) {
            val backend = Backend()
            val result = AssistantTranslationEngine.run(request.copy(text = literal), backend, { true })
            assertEquals(AssistantTranslationEngine.Result.Success(literal, "zxx", "tr"), result)
            assertTrue(backend.calls.isEmpty())
        }
    }

    @Test fun firstProgressCanRetireTheOwnerBeforeDetection() = runBlocking<Unit> {
        val backend = Backend()
        var alive = true
        try {
            AssistantTranslationEngine.run(request, backend, { alive }, progress = { alive = false })
            fail("Retired owner must not continue")
        } catch (_: CancellationException) { }
        assertTrue(backend.calls.isEmpty())
    }

    @Test fun retirementBetweenFieldsStopsTheNextCallAndClosesOneSession() = runBlocking<Unit> {
        var alive = true
        val backend = Backend().apply { translate = { alive = false; "sebze" } }
        try {
            AssistantTranslationEngine.run(request.copy(text = "vegetable AB-12345 fruit"), backend, { alive })
            fail("Retired owner must not publish")
        } catch (_: CancellationException) { }
        assertEquals(listOf("identify:vegetable fruit", "inventory", "open:en:tr", "translate:vegetable", "close"), backend.calls)
    }

    @Test fun totalBudgetCoversRepeatedOutputAndLiteralFieldsWithoutTruncation() = runBlocking<Unit> {
        val backend = Backend().apply { translate = { "a".repeat(2046) } }
        val result = AssistantTranslationEngine.run(request.copy(text = "fruit AB-12345 fruit"), backend, { true })
        assertTrue(result is AssistantTranslationEngine.Result.Unavailable)
        assertEquals(1, backend.calls.count { it.startsWith("translate:") })
        assertEquals("close", backend.calls.last())
    }

    @Test fun aBlankPartCannotSilentlyReturnOnlyTheIdentifier() = runBlocking<Unit> {
        val backend = Backend().apply { translate = { " " } }
        val result = AssistantTranslationEngine.run(request.copy(text = "fruit AB-12345"), backend, { true })
        assertTrue(result is AssistantTranslationEngine.Result.Unavailable)
        assertEquals("close", backend.calls.last())
    }

    @Test fun naturalRequestUsesTheExactDetectedPairAndClosesTheClient() = runBlocking<Unit> {
        val backend = Backend(); val status = mutableListOf<String>()
        val result = AssistantTranslationEngine.run(request, backend, { true }, { status += it })
        assertEquals(AssistantTranslationEngine.Result.Success("sebze", "en", "tr"), result)
        assertEquals(listOf("identify:vegetable", "inventory", "open:en:tr", "translate:vegetable", "close"), backend.calls)
        assertEquals(listOf("Checking on-device translation…", "Translating on this device…"), status)
    }
    @Test fun explicitSourceSkipsDetectionAndChecksBothNonEnglishPacks() = runBlocking<Unit> {
        val backend = Backend().apply { installed = setOf("fr") }
        val result = AssistantTranslationEngine.run(AssistantTranslationRequest("bonjour", "tr", "fr"), backend, { true })
        assertTrue(result is AssistantTranslationEngine.Result.Unavailable && result.missingPacks)
        assertEquals(listOf("inventory"), backend.calls)
        assertTrue((result as AssistantTranslationEngine.Result.Unavailable).message.contains("Turkish"))
    }
    @Test fun absentPacksStopBeforeOpeningATranslatorWithoutNetworkFallback() = runBlocking<Unit> {
        val backend = Backend().apply { installed = emptySet() }
        val result = AssistantTranslationEngine.run(request, backend, { true }) as AssistantTranslationEngine.Result.Unavailable
        assertTrue(result.missingPacks); assertTrue(result.message.contains("Nothing was downloaded or sent online"))
        assertEquals(listOf("identify:vegetable", "inventory"), backend.calls)
    }
    @Test fun ambiguousSourceAsksForSourceWithoutTryingAnyPack() = runBlocking<Unit> {
        val backend = Backend().apply { detected = null }
        val result = AssistantTranslationEngine.run(request, backend, { true }) as AssistantTranslationEngine.Result.Unavailable
        assertTrue(result.message.contains("source language is unclear")); assertFalse(result.missingPacks)
        assertEquals(listOf("identify:vegetable"), backend.calls)
    }
    @Test fun alreadyTargetLanguageNeedsNoPackOrTranslation() = runBlocking<Unit> {
        val backend = Backend().apply { detected = "tr"; installed = emptySet() }
        assertEquals(AssistantTranslationEngine.Result.Success("vegetable", "tr", "tr"), AssistantTranslationEngine.run(request, backend, { true }))
        assertEquals(listOf("identify:vegetable"), backend.calls)
    }
    @Test fun ownedTimeoutIsVisibleAndClosesClientWithoutCancelingParent() = runBlocking<Unit> {
        val backend = Backend().apply { translate = { awaitCancellation() } }
        val result = AssistantTranslationEngine.run(request, backend, { true }, timeoutMs = 25) as AssistantTranslationEngine.Result.Unavailable
        assertTrue(result.message.contains("timed out")); assertTrue(currentCoroutineContext().isActive)
        assertEquals("close", backend.calls.last())
    }
    @Test fun missingInventoryAlsoHasTheSameTotalDeadline() = runBlocking<Unit> {
        val backend = Backend().apply { identify = { awaitCancellation() } }
        val result = AssistantTranslationEngine.run(request, backend, { true }, timeoutMs = 25) as AssistantTranslationEngine.Result.Unavailable
        assertTrue(result.message.contains("timed out")); assertEquals(listOf("identify:vegetable"), backend.calls)
    }
    @Test fun parentCancelClosesClientAndCannotBecomeAFailureOrSuccessCard() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>(); val backend = Backend().apply {
            translate = { entered.complete(Unit); awaitCancellation() }
        }
        var published = false
        val task = launch { AssistantTranslationEngine.run(request, backend, { true }); published = true }
        entered.await(); task.cancelAndJoin()
        assertFalse(published); assertEquals("close", backend.calls.last())
    }
    @Test fun retiredOwnerBlocksLateNativeSuccessAndStillClosesClient() = runBlocking<Unit> {
        var owner = true; val backend = Backend().apply { translate = { owner = false; "late" } }
        try { AssistantTranslationEngine.run(request, backend, { owner }); fail("Retired owner must not publish") }
        catch (_: CancellationException) { }
        assertEquals("close", backend.calls.last())
    }
    @Test fun retirementInProgressCallbackCannotOpenANativeClient() = runBlocking<Unit> {
        var owner = true; val backend = Backend()
        try { AssistantTranslationEngine.run(request, backend, { owner }, { if (it.startsWith("Translating")) owner = false }); fail("Retired owner") }
        catch (_: CancellationException) { }
        assertEquals(listOf("identify:vegetable", "inventory"), backend.calls)
    }
    @Test fun nativeFailureClosesClientAndDoesNotExposeRawErrorOrFallThrough() = runBlocking<Unit> {
        val backend = Backend().apply { translate = { error("private native detail") } }
        val result = AssistantTranslationEngine.run(request, backend, { true }) as AssistantTranslationEngine.Result.Unavailable
        assertFalse(result.message.contains("private native detail")); assertEquals("close", backend.calls.last())
    }
    @Test fun cancelDuringUncooperativeNativeReturnIsRecheckedBeforePublication() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val backend = Backend().apply { translate = { withContext(NonCancellable) { entered.complete(Unit); release.await(); "late" } } }
        var published = false
        val task = launch { AssistantTranslationEngine.run(request, backend, { true }); published = true }
        entered.await(); task.cancel(); release.complete(Unit); task.join()
        assertFalse(published); assertEquals("close", backend.calls.last())
    }
}
