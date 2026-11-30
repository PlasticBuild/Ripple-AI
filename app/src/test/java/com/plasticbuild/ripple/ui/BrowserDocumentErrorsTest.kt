package com.plasticbuild.ripple.ui

import org.junit.Assert.*
import org.junit.Test

class BrowserDocumentErrorsTest {
    private val source = "https://lens.google.com/uploadbyurl?url=https%3A%2F%2Fexample.invalid%2Fcrop.jpg"
    private val alternate = "https://lens.google.com/v3/upload?url=https%3A%2F%2Fexample.invalid%2Fcrop.jpg"
    private val text = "https://www.google.com/search?q=synthetic"

    @Test fun realDeviceErrorBeforeStartedKeepsImageRetryAvailable() {
        val state = BrowserDocumentErrors()
        state.expect(source); state.requested(source)
        state.failed(source, "image unavailable", image = true)
        assertEquals(BrowserDocumentErrors.Failure("image unavailable", true), state.started(source, source)?.failure)
        state.finished(source)
        assertEquals("Finishing a404 document is not evidence of success",
            "image unavailable", state.started(source, source)?.failure?.message)
    }

    @Test fun realDeviceTextErrorBeforeStartedKeepsOrdinaryRetry() {
        val state = BrowserDocumentErrors()
        state.expect(text); state.requested(text)
        state.failed(text, "not found")
        assertEquals(BrowserDocumentErrors.Failure("not found", false), state.started(text, text)?.failure)
    }

    @Test fun normalStartThenErrorAlsoRetainsFailure() {
        val state = BrowserDocumentErrors()
        state.expect(text); state.requested(text)
        assertEquals(BrowserDocumentErrors.Snapshot(text, null), state.started(text, text))
        assertEquals("not found", state.failed(text, "not found")?.failure?.message)
        state.finished(text)
        assertEquals("not found", state.started(text, text)?.failure?.message)
    }

    @Test fun alternateErrorSurvivesLateSourceStartAndFinish() {
        val state = BrowserDocumentErrors()
        state.expect(source); state.requested(source); state.failed(source, "first", true)
        state.expect(alternate); state.requested(alternate); state.failed(alternate, "final", true)
        assertNull(state.started(source, alternate))
        state.finished(source)
        assertNull(state.failed(source, "stale", true, visibleUrl = alternate, redirect = true))
        assertEquals(BrowserDocumentErrors.Failure("final", true), state.started(alternate, alternate)?.failure)
    }

    @Test fun explicitNewCropRejectsOldErrorsBeforeItsFirstRequest() {
        val next = "$source&new=crop"
        val state = BrowserDocumentErrors()
        state.expect(source); state.requested(source); state.failed(source, "old", true)
        state.expect(next)
        state.requested(source) // An old queued request cannot replace an explicit target.
        assertNull(state.failed(source, "late", true, visibleUrl = source))
        assertNull(state.started(source, source))
        state.requested(next)
        assertEquals(BrowserDocumentErrors.Snapshot(next, null), state.started(next, next))
    }

    @Test fun observedNewRequestRejectsQueuedFallbackBeforeVisibleUrlChanges() {
        val state = BrowserDocumentErrors()
        state.expect(source); state.requested(source)
        val failure = requireNotNull(state.failed(source, "image unavailable", true))
        assertTrue(state.ownsFailure(failure))
        state.requested(text) // WebView.url may still be source until its UI callback.
        assertFalse(state.ownsFailure(failure))
        assertNull(state.started(source, source))
        assertEquals(BrowserDocumentErrors.Snapshot(text, null), state.started(text, text))
    }

    @Test fun sameUrlReloadRejectsQueuedFallbackFromPriorFailure() {
        val state = BrowserDocumentErrors()
        state.expect(source); state.requested(source)
        val failure = requireNotNull(state.failed(source, "image unavailable", true))
        state.expect(source)
        assertFalse(state.ownsFailure(failure))
        state.requested(source)
        val nextFailure = requireNotNull(state.failed(source, "image unavailable", true))
        assertFalse(state.ownsFailure(failure))
        assertTrue(state.ownsFailure(nextFailure))
    }

    @Test fun tlsFailureBeforeStartedRemainsVisibleUntilExplicitRetry() {
        val message = "This page's secure connection could not be verified."
        val state = BrowserDocumentErrors()
        state.expect(text)
        state.failed(text, message, visibleUrl = source)
        assertEquals(BrowserDocumentErrors.Failure(message, false), state.started(text, text)?.failure)
        state.expect(text); state.requested(text)
        assertEquals(BrowserDocumentErrors.Snapshot(text, null), state.started(text, text))
    }

    @Test fun staleTlsFailureCannotReplaceCurrentDocumentError() {
        val state = BrowserDocumentErrors()
        state.expect(source); state.requested(source)
        state.expect(text); state.requested(text); state.failed(text, "current HTTP failure")
        assertNull(state.failed(source, "old TLS failure", visibleUrl = text))
        assertEquals("current HTTP failure", state.started(text, text)?.failure?.message)
    }

    @Test fun explicitSameUrlReloadStartsCleanAndCanSucceed() {
        val state = BrowserDocumentErrors()
        state.expect(text); state.requested(text); state.failed(text, "old")
        state.finished(text)
        state.expect(text); state.requested(text)
        assertEquals(BrowserDocumentErrors.Snapshot(text, null), state.started(text, text))
        state.finished(text)
        assertEquals(BrowserDocumentErrors.Snapshot(text, null), state.started(text, text))
    }

    @Test fun browserInitiatedSameUrlNewRequestClearsOldFailure() {
        val state = BrowserDocumentErrors()
        state.expect(text); state.requested(text); state.failed(text, "old")
        state.requested(text)
        assertEquals(BrowserDocumentErrors.Snapshot(text, null), state.started(text, text))
    }

    @Test fun redirectFailureBeforeStartIsAdoptedWithoutAnotherInterception() {
        val finalUrl = "https://www.google.com/search?redirected=synthetic"
        val state = BrowserDocumentErrors()
        state.expect(text); state.requested(text)
        assertEquals("redirect failed", state.failed(finalUrl, "redirect failed", visibleUrl = finalUrl)?.failure?.message)
        assertEquals("redirect failed", state.started(finalUrl, finalUrl)?.failure?.message)
        assertNull(state.failed(text, "old source", visibleUrl = finalUrl))
    }

    @Test fun flaggedRedirectDnsFailureCanPrecedeWebViewUrlChange() {
        val finalUrl = "https://redirect.invalid/search"
        val state = BrowserDocumentErrors()
        state.expect(text); state.requested(text)
        assertEquals("DNS failure", state.failed(finalUrl, "DNS failure", visibleUrl = text, redirect = true)?.failure?.message)
        assertEquals("DNS failure", state.started(finalUrl, finalUrl)?.failure?.message)
    }

    @Test fun explicitTargetDnsFailureIsNotHiddenByPriorVisiblePage() {
        val state = BrowserDocumentErrors()
        state.expect(text)
        assertEquals("DNS failure", state.failed(text, "DNS failure", visibleUrl = source)?.failure?.message)
        assertEquals("DNS failure", state.started(text, text)?.failure?.message)
    }

    @Test fun successfulRedirectAndExplicitBackClearPriorError() {
        val finalUrl = "https://www.google.com/search?success=true"
        val state = BrowserDocumentErrors()
        state.expect(text); state.requested(text)
        assertEquals(BrowserDocumentErrors.Snapshot(finalUrl, null), state.started(finalUrl, finalUrl))
        state.failed(finalUrl, "later failure"); state.finished(finalUrl)
        state.expect(text) // The app's Back action declares its history destination.
        assertEquals(BrowserDocumentErrors.Snapshot(text, null), state.started(text, text))
    }

    @Test fun cachedHistoryStartCanReturnAfterCompletedDocumentWithoutRequest() {
        val state = BrowserDocumentErrors()
        state.expect(source); state.requested(source); state.started(source, source); state.finished(source)
        state.expect(alternate); state.requested(alternate); state.started(alternate, alternate); state.finished(alternate)
        assertEquals(BrowserDocumentErrors.Snapshot(source, null), state.started(source, source))
    }

    // Scale continuity regressions.
    private val scaleOwner = BrowserScaleContinuity.Owner(1, 1)
    private val scaleInitial = BrowserScaleContinuity.Viewport(1080, 1200, 420)
    private val scaleAllowed = BrowserScaleContinuity.Eligibility(true, true, true, true, true, true, true)

    private fun seededScalePolicy(): BrowserScaleContinuity = BrowserScaleContinuity().also {
        assertTrue(it.beginDocument(scaleOwner, scaleInitial))
        assertTrue(it.observeScaleCallback(scaleOwner, 2.625, 2.625, scaleInitial))
        assertTrue(it.seedFromSettledObservedCallback(scaleOwner, scaleAllowed))
    }

    @Test fun scaleUnknownWithoutCallbackSkipsAndConsumesSettlement() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        assertFalse(state.seedFromSettledObservedCallback(scaleOwner, scaleAllowed))
        val next = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, next))
        assertNull(state.consumeAfterVisualSettlement(ticket, next, scaleAllowed))
        state.observeScaleCallback(scaleOwner, 2.625, 2.10, next)
        assertNull(state.consumeAfterVisualSettlement(ticket, next, scaleAllowed))
    }

    @Test fun scaleFirstSameDensityResizeSeedsOnlyFromItsRealOldCallback() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        val next = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, next))
        state.observeScaleCallback(scaleOwner, 2.625, 2.10, next)
        val adjustment = requireNotNull(state.consumeAfterVisualSettlement(ticket, next, scaleAllowed))
        assertEquals(1.25f, adjustment.factor, .00001f)
        assertEquals(2.625, adjustment.targetScale, .000001)
        assertTrue(adjustment.usedSameDensityOldCallbackSeed)
        assertNull(state.consumeAfterVisualSettlement(ticket, next, scaleAllowed))
    }

    @Test fun scaleUnknownSimultaneousDensityAndWidthChangeDoesNotGuessOldDensity() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        val next = scaleInitial.copy(width = 1296, dpi = 483)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, next))
        state.observeScaleCallback(scaleOwner, 3.01875, 3.6225, next)
        assertNull(state.consumeAfterVisualSettlement(ticket, next, scaleAllowed))
    }

    @Test fun scaleObservedConfigDensityBeforeWidthAllowsCurrentDensityOldCallbackSeed() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        // Record incoming native resources dpi at config/width start, without
        // pretending a cached callback was observed at this new density.
        val config = scaleInitial.copy(dpi = 483)
        state.viewportChanged(scaleOwner, config)
        val narrow = config.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        state.observeScaleCallback(scaleOwner, 3.01875, 2.415, narrow)
        val result = requireNotNull(state.consumeAfterVisualSettlement(ticket, narrow, scaleAllowed))
        assertEquals(1.25f, result.factor, .00001f)
        assertEquals(3.01875, result.targetScale, .000001)
        assertTrue(result.usedSameDensityOldCallbackSeed)
    }

    @Test fun scaleClampedCorrectionCallbackDoesNotAccumulateIntoPreferredZoom() {
        val state = seededScalePolicy()
        val narrow = scaleInitial.copy(width = 864)
        val first = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        state.observeScaleCallback(scaleOwner, 2.625, 2.10, narrow)
        assertEquals(1.25f, requireNotNull(state.consumeAfterVisualSettlement(first, narrow, scaleAllowed)).factor, .00001f)
        state.observeScaleCallback(scaleOwner, 2.10, 2.20, narrow) // A hypothetical clamp, not a user pinch.
        assertFalse(state.seedFromSettledObservedCallback(scaleOwner, scaleAllowed))
        val wide = scaleInitial.copy(width = 1296)
        val second = requireNotNull(state.viewportChanged(scaleOwner, wide))
        state.observeScaleCallback(scaleOwner, 2.20, 3.30, wide)
        assertEquals(2.625, requireNotNull(state.consumeAfterVisualSettlement(second, wide, scaleAllowed)).targetScale, .000001)
    }

    @Test fun scaleKnownPreferenceUsesNewDensityButRequiresNewRealCallback() {
        val state = seededScalePolicy()
        val next = scaleInitial.copy(dpi = 483)
        val missing = requireNotNull(state.viewportChanged(scaleOwner, next))
        assertNull(state.consumeAfterVisualSettlement(missing, next, scaleAllowed))
        val wider = next.copy(width = 1296)
        val known = requireNotNull(state.viewportChanged(scaleOwner, wider))
        state.observeScaleCallback(scaleOwner, 3.01875, 3.6225, wider)
        assertEquals(3.01875, requireNotNull(state.consumeAfterVisualSettlement(known, wider, scaleAllowed)).targetScale, .000001)
    }

    @Test fun scaleHeightOnlyImeChangeCannotOriginateCorrection() {
        val state = seededScalePolicy()
        assertNull(state.viewportChanged(scaleOwner, scaleInitial.copy(height = 700)))
    }

    @Test fun scaleNewerResizeRejectsOldTicketWithoutConsumingCurrentOne() {
        val state = seededScalePolicy()
        val narrow = scaleInitial.copy(width = 864)
        val stale = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        val wide = scaleInitial.copy(width = 1296)
        val current = requireNotNull(state.viewportChanged(scaleOwner, wide))
        state.observeScaleCallback(scaleOwner, 2.10, 3.15, wide)
        assertNull(state.consumeAfterVisualSettlement(stale, wide, scaleAllowed))
        assertEquals(2.625, requireNotNull(state.consumeAfterVisualSettlement(current, wide, scaleAllowed)).targetScale, .000001)
    }

    @Test fun scaleGenuineInputInvalidatesPendingAndPinchRequiresFreshCallback() {
        val state = seededScalePolicy()
        val next = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, next))
        state.observeScaleCallback(scaleOwner, 2.625, 2.10, next)
        state.genuineInput(scaleOwner)
        assertNull(state.consumeAfterVisualSettlement(ticket, next, scaleAllowed))
        val noCallback = requireNotNull(state.genuinePinchStarted(scaleOwner))
        assertFalse(state.acceptSettledGenuinePinch(noCallback, scaleAllowed))
        val pinch = requireNotNull(state.genuinePinchStarted(scaleOwner))
        state.observeScaleCallback(scaleOwner, 2.10, 3.0, next)
        assertTrue(state.acceptSettledGenuinePinch(pinch, scaleAllowed))
        assertFalse(state.acceptSettledGenuinePinch(pinch, scaleAllowed))
        val wide = next.copy(width = 1296)
        val afterPinch = requireNotNull(state.viewportChanged(scaleOwner, wide))
        state.observeScaleCallback(scaleOwner, 3.0, 4.5, wide)
        assertEquals(3.0, requireNotNull(state.consumeAfterVisualSettlement(afterPinch, wide, scaleAllowed)).targetScale, .000001)
    }

    @Test fun scaleStalePinchDocumentAndReleasedOwnerCannotPublish() {
        val state = seededScalePolicy()
        val pinch = requireNotNull(state.genuinePinchStarted(scaleOwner))
        val nextOwner = scaleOwner.copy(documentGeneration = 2)
        state.beginDocument(nextOwner, scaleInitial)
        assertFalse(state.observeScaleCallback(scaleOwner, 2.625, 3.0, scaleInitial))
        assertFalse(state.acceptSettledGenuinePinch(pinch, scaleAllowed))
        state.release()
        assertNull(state.viewportChanged(nextOwner, scaleInitial.copy(width = 864)))
    }

    @Test fun scaleImmediateEligibilityRecheckRejectsEveryInactiveSurfaceGuard() {
        val blocked = listOf(scaleAllowed.copy(visible = false), scaleAllowed.copy(resumed = false),
            scaleAllowed.copy(privacyActive = false), scaleAllowed.copy(mainDocument = false),
            scaleAllowed.copy(popupFree = false), scaleAllowed.copy(preparationIdle = false), scaleAllowed.copy(chooserIdle = false))
        for (eligibility in blocked) {
            val state = seededScalePolicy()
            val next = scaleInitial.copy(width = 864)
            val ticket = requireNotNull(state.viewportChanged(scaleOwner, next))
            state.observeScaleCallback(scaleOwner, 2.625, 2.10, next)
            assertNull(state.consumeAfterVisualSettlement(ticket, next, eligibility))
            assertNull(state.consumeAfterVisualSettlement(ticket, next, scaleAllowed))
        }
    }

    @Test fun scaleOnePercentDeadbandConsumesWithoutZoomOrRetry() {
        val state = seededScalePolicy()
        val next = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, next))
        state.observeScaleCallback(scaleOwner, 2.625, 2.625 / 1.005, next)
        assertNull(state.consumeAfterVisualSettlement(ticket, next, scaleAllowed))
        state.observeScaleCallback(scaleOwner, 2.625, 2.10, next)
        assertNull(state.consumeAfterVisualSettlement(ticket, next, scaleAllowed))
    }

    @Test fun scaleNonfiniteAndOutOfRangeFactorsFailClosed() {
        val state = seededScalePolicy()
        val next = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, next))
        assertFalse(state.observeScaleCallback(scaleOwner, 2.625, Double.NaN, next))
        assertFalse(state.observeScaleCallback(scaleOwner, 2.625, Double.POSITIVE_INFINITY, next))
        assertNull(state.consumeAfterVisualSettlement(ticket, next, scaleAllowed))
        for (outOfRange in listOf(.00001, 1000.0)) {
            val separate = seededScalePolicy()
            val separateTicket = requireNotNull(separate.viewportChanged(scaleOwner, next))
            separate.observeScaleCallback(scaleOwner, 2.625, outOfRange, next)
            assertNull(separate.consumeAfterVisualSettlement(separateTicket, next, scaleAllowed))
        }
    }

    @Test fun scaleInvalidViewportRetiresPendingRatherThanReusingOldGeometry() {
        val state = seededScalePolicy()
        val next = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, next))
        state.observeScaleCallback(scaleOwner, 2.625, 2.10, next)
        assertNull(state.viewportChanged(scaleOwner, next.copy(dpi = 0)))
        assertNull(state.consumeAfterVisualSettlement(ticket, next, scaleAllowed))
    }

    @Test fun scaleGenuineInputPreventsInitialSeedFromPreInputCallback() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        state.observeScaleCallback(scaleOwner, 2.625, 2.625, scaleInitial)
        state.genuineInput(scaleOwner)
        assertFalse(state.seedFromSettledObservedCallback(scaleOwner, scaleAllowed))
    }

    @Test fun scaleRoundedNativeFactorBelowWebViewMinimumIsConsumedWithoutZoom() {
        val next = scaleInitial.copy(width = 864)
        // Both legal Double ratios become the same Float below WebView's Double minimum.
        for (ratio in listOf(.01, .0100000001)) {
            assertTrue(ratio >= .01)
            assertTrue(ratio.toFloat().toDouble() < .01)
            val state = seededScalePolicy()
            val ticket = requireNotNull(state.viewportChanged(scaleOwner, next))
            state.observeScaleCallback(scaleOwner, 2.625, 2.625 / ratio, next)
            assertNull(state.consumeAfterVisualSettlement(ticket, next, scaleAllowed))
            assertNull(state.consumeAfterVisualSettlement(ticket, next, scaleAllowed))
        }
    }

    @Test fun scaleNearestLegalNativeMinimumAndExactMaximumRemainAllowedOnce() {
        val next = scaleInitial.copy(width = 864)
        for (nativeRatio in listOf(java.lang.Math.nextUp(.01f), 100f)) {
            val state = seededScalePolicy()
            val ticket = requireNotNull(state.viewportChanged(scaleOwner, next))
            state.observeScaleCallback(scaleOwner, 2.625, 2.625 / nativeRatio.toDouble(), next)
            val adjustment = requireNotNull(state.consumeAfterVisualSettlement(ticket, next, scaleAllowed))
            assertEquals(nativeRatio, adjustment.factor, 0f)
            assertTrue(adjustment.factor.toDouble() >= .01 && adjustment.factor.toDouble() <= 100.0)
            assertNull(state.consumeAfterVisualSettlement(ticket, next, scaleAllowed))
        }
    }

    @Test fun scaleSameDensityWidthRestoresLearnedPreferenceWithoutAnotherCallback() {
        val state = seededScalePolicy()
        val pinch = requireNotNull(state.genuinePinchStarted(scaleOwner))
        state.observeScaleCallback(scaleOwner, 2.625, 5.54401, scaleInitial)
        assertTrue(state.acceptSettledGenuinePinch(pinch, scaleAllowed))
        state.observeScaleCallback(scaleOwner, 5.54401, .65625, scaleInitial) // Programmatic clamp.
        val narrow = scaleInitial.copy(width = 864, height = 1100)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        assertTrue(state.canSettleFromSameDensityCallback(ticket, narrow))
        val result = requireNotNull(state.consumeAfterVisualSettlement(ticket, narrow, scaleAllowed))
        assertEquals(5.54401, result.targetScale, .000001)
        assertEquals((5.54401 / .65625).toFloat(), result.factor, .000001f)
        assertFalse(result.usedSameDensityOldCallbackSeed)
        assertNull(state.consumeAfterVisualSettlement(ticket, narrow, scaleAllowed))
    }

    @Test fun scaleFreshWidthCallbackSupersedesPriorActualSample() {
        val state = seededScalePolicy()
        state.observeScaleCallback(scaleOwner, 2.625, .65625, scaleInitial)
        val narrow = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        assertTrue(state.canSettleFromSameDensityCallback(ticket, narrow))
        state.observeScaleCallback(scaleOwner, .65625, .7875, narrow)
        assertFalse(state.canSettleFromSameDensityCallback(ticket, narrow))
        val result = requireNotNull(state.consumeAfterVisualSettlement(ticket, narrow, scaleAllowed))
        assertEquals((2.625 / .7875).toFloat(), result.factor, .000001f)
        assertEquals(2.625, result.targetScale, .000001)
    }

    @Test fun scaleWidthCarryIsRetiredByGenuineInputOrChangedDensity() {
        val state = seededScalePolicy()
        val narrow = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        assertTrue(state.canSettleFromSameDensityCallback(ticket, narrow))
        state.genuineInput(scaleOwner)
        assertFalse(state.canSettleFromSameDensityCallback(ticket, narrow))
        assertNull(state.consumeAfterVisualSettlement(ticket, narrow, scaleAllowed))

        val densityState = seededScalePolicy()
        val changedDensity = narrow.copy(dpi = 483)
        val densityTicket = requireNotNull(densityState.viewportChanged(scaleOwner, changedDensity))
        assertFalse(densityState.canSettleFromSameDensityCallback(densityTicket, changedDensity))
        assertNull(densityState.consumeAfterVisualSettlement(densityTicket, changedDensity, scaleAllowed))
    }

    @Test fun scalePriorCallbackCannotEstablishInitialPreferenceAtWidthSettlement() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        state.observeScaleCallback(scaleOwner, 2.625, 2.625, scaleInitial)
        val narrow = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        assertFalse(state.canSettleFromSameDensityCallback(ticket, narrow))
        assertNull(state.consumeAfterVisualSettlement(ticket, narrow, scaleAllowed))
        assertFalse(state.seedFromSettledObservedCallback(scaleOwner, scaleAllowed))
    }

    @Test fun scaleRepeatedHeightRelayoutPreservesUnknownWidthsRealCurrentDensitySeed() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        val config = scaleInitial.copy(dpi = 483, height = 1589)
        state.viewportChanged(scaleOwner, config) // No callback/initial preference.
        val narrow = config.copy(width = 864, height = 1520)
        val width = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        state.observeScaleCallback(scaleOwner, 3.01875, 2.602994, narrow)
        val first = narrow.copy(height = 1511)
        val heightOne = requireNotNull(state.continueHeightChange(scaleOwner, width, first, scaleAllowed, true))
        val second = first.copy(height = 1503)
        val heightTwo = requireNotNull(state.continueHeightChange(scaleOwner, heightOne, second, scaleAllowed, true))
        assertFalse(state.canSettleHeightContinuation(width, second))
        assertNull(state.consumeAfterVisualSettlement(heightOne, second, scaleAllowed))
        assertTrue(state.canSettleHeightContinuation(heightTwo, second))
        val result = requireNotNull(state.consumeAfterVisualSettlement(heightTwo, second, scaleAllowed))
        assertTrue(result.usedSameDensityOldCallbackSeed)
        assertEquals(3.01875, result.targetScale, .000001)
        assertEquals((3.01875 / 2.602994).toFloat(), result.factor, .000001f)
        assertNull(state.consumeAfterVisualSettlement(heightTwo, second, scaleAllowed))
    }

    @Test fun scaleFreshCallbackAtRetargetedHeightSupersedesCarriedObservation() {
        val state = seededScalePolicy()
        val narrow = scaleInitial.copy(width = 864)
        val width = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        state.observeScaleCallback(scaleOwner, 2.625, 2.1, narrow)
        val shorter = narrow.copy(height = 1100)
        val height = requireNotNull(state.continueHeightChange(scaleOwner, width, shorter, scaleAllowed, true))
        assertTrue(state.canSettleHeightContinuation(height, shorter))
        state.observeScaleCallback(scaleOwner, 2.1, 2.25, shorter)
        assertFalse(state.canSettleHeightContinuation(height, shorter))
        val result = requireNotNull(state.consumeAfterVisualSettlement(height, shorter, scaleAllowed))
        assertEquals((2.625 / 2.25).toFloat(), result.factor, .000001f)
        assertEquals(2.625, result.targetScale, .000001)
    }

    @Test fun scaleKnownTargetAndPriorActualClampSurviveWidthThenRepeatedHeightsWithoutCallback() {
        val state = seededScalePolicy()
        val pinch = requireNotNull(state.genuinePinchStarted(scaleOwner))
        state.observeScaleCallback(scaleOwner, 2.625, 5.54401, scaleInitial)
        assertTrue(state.acceptSettledGenuinePinch(pinch, scaleAllowed))
        state.observeScaleCallback(scaleOwner, 5.54401, .65625, scaleInitial)
        val narrow = scaleInitial.copy(width = 864)
        val width = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        val first = narrow.copy(height = 1180)
        val heightOne = requireNotNull(state.continueHeightChange(scaleOwner, width, first, scaleAllowed, true))
        val second = first.copy(height = 1160)
        val heightTwo = requireNotNull(state.continueHeightChange(scaleOwner, heightOne, second, scaleAllowed, true))
        val result = requireNotNull(state.consumeAfterVisualSettlement(heightTwo, second, scaleAllowed))
        assertFalse(result.usedSameDensityOldCallbackSeed)
        assertEquals(5.54401, result.targetScale, .000001)
        assertEquals((5.54401 / .65625).toFloat(), result.factor, .000001f)
    }

    @Test fun scaleHeightRetargetRejectsInputDensityOwnerDeadlineAndEligibilityRetirement() {
        val narrow = scaleInitial.copy(width = 864)
        val shorter = narrow.copy(height = 1100)
        for (reason in 0..4) {
            val state = seededScalePolicy()
            val width = requireNotNull(state.viewportChanged(scaleOwner, narrow))
            state.observeScaleCallback(scaleOwner, 2.625, 2.1, narrow)
            when (reason) {
                0 -> state.genuineInput(scaleOwner)
                1 -> state.viewportChanged(scaleOwner, narrow.copy(dpi = 483))
                2 -> state.beginDocument(scaleOwner.copy(documentGeneration = 2), scaleInitial)
            }
            assertNull(state.continueHeightChange(scaleOwner, width, shorter,
                if (reason == 4) scaleAllowed.copy(privacyActive = false) else scaleAllowed, reason != 3))
            assertNull(state.consumeAfterVisualSettlement(width, narrow, scaleAllowed))
        }
    }

    @Test fun scaleHeightAloneOrUnknownPriorSampleCannotOriginateOrSeedCorrection() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        state.observeScaleCallback(scaleOwner, 2.625, 2.625, scaleInitial)
        val fake = BrowserScaleContinuity.Settlement(scaleOwner, 0, 0)
        assertNull(state.continueHeightChange(scaleOwner, fake, scaleInitial.copy(height = 1100), scaleAllowed, true))
        val narrow = scaleInitial.copy(width = 864)
        val width = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        val shorter = narrow.copy(height = 1100)
        val height = requireNotNull(state.continueHeightChange(scaleOwner, width, shorter, scaleAllowed, true))
        assertFalse(state.canSettleHeightContinuation(height, shorter))
        assertNull(state.consumeAfterVisualSettlement(height, shorter, scaleAllowed))
        assertFalse(state.seedFromSettledObservedCallback(scaleOwner, scaleAllowed))
    }

    @Test fun scaleHeightBeforeFirstWidthCallbackRetainsWidthOriginForCurrentDensitySeed() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        val config = scaleInitial.copy(dpi = 483)
        state.viewportChanged(scaleOwner, config)
        val narrow = config.copy(width = 864)
        val width = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        val shorter = narrow.copy(height = 1100)
        val height = requireNotNull(state.continueHeightChange(scaleOwner, width, shorter, scaleAllowed, true))
        assertFalse(state.canSettleHeightContinuation(height, shorter))
        state.observeScaleCallback(scaleOwner, 3.01875, 2.602994, shorter)
        val result = requireNotNull(state.consumeAfterVisualSettlement(height, shorter, scaleAllowed))
        assertEquals(3.01875, result.targetScale, .000001)
        assertTrue(result.usedSameDensityOldCallbackSeed)
    }

    // Strict shipping renderer path. The original 43 callback-reference tests above
    // remain byte-exact; Android no longer calls their legacy consume APIs.
    private fun renderer(viewport: BrowserScaleContinuity.Viewport, scale: Double,
        dpr: Double = 2.625) = BrowserScaleContinuity.RendererObservation(viewport.width / scale, dpr, scale / dpr)
    private fun rendererContext(deadline: Long = 2_000L) = BrowserScaleContinuity.RendererContext(10L, 20L, deadline)
    private fun rendererSeededPolicy(actual: Double = 2.625): BrowserScaleContinuity = BrowserScaleContinuity().also {
        assertTrue(it.beginDocument(scaleOwner, scaleInitial))
        assertTrue(it.observeScaleCallback(scaleOwner, actual, actual, scaleInitial))
        val context = rendererContext()
        val initial = requireNotNull(it.beginRendererInitial(scaleOwner, scaleInitial, context, 100L, scaleAllowed))
        val observation = renderer(scaleInitial, actual)
        val seeded = requireNotNull(it.consumeRendererPair(initial, context, 200L, scaleInitial,
            scaleAllowed, observation, observation))
        assertTrue(seeded.preferenceAccepted)
        assertNull(seeded.adjustment)
    }

    @Test fun rendererKnownTargetUsesCurrentRendererDenominatorNotQueuedOldDpiCallback() {
        val state = rendererSeededPolicy()
        val outbound = scaleInitial.copy(width = 864, dpi = 483)
        val first = requireNotNull(state.viewportChanged(scaleOwner, outbound))
        state.observeScaleCallback(scaleOwner, 3.01875, 2.415, outbound)
        val context = rendererContext()
        val attempt = requireNotNull(state.beginRendererWidth(first, outbound, context, 100L, scaleAllowed))
        val observation = renderer(outbound, 2.415, 3.01875)
        assertEquals(3.01875, requireNotNull(state.consumeRendererPair(attempt, context, 200L,
            outbound, scaleAllowed, observation, observation)).adjustment!!.targetScale, .000001)
        val returning = scaleInitial.copy(height = 1416)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, returning))
        state.observeScaleCallback(scaleOwner, 2.263473, 3.773437, returning)
        val returned = requireNotNull(state.beginRendererWidth(ticket, returning, context, 300L, scaleAllowed))
        val currentRenderer = renderer(returning, 3.281249)
        val result = requireNotNull(state.consumeRendererPair(returned, context, 400L,
            returning, scaleAllowed, currentRenderer, currentRenderer))
        assertEquals(.8f, result.adjustment!!.factor, .000001f)
        assertEquals(2.625, result.adjustment!!.targetScale, .000001)
        assertFalse(result.preferenceAccepted)
        assertNull(state.consumeRendererPair(returned, context, 401L, returning, scaleAllowed, currentRenderer, currentRenderer))
    }

    @Test fun rendererSelfConsistentOldDensityFrameCannotPassCurrentDpiCorroboration() {
        val state = rendererSeededPolicy()
        val next = scaleInitial.copy(width = 864, dpi = 483)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, next))
        state.observeScaleCallback(scaleOwner, 3.01875, 3.773437, next)
        val context = rendererContext()
        val attempt = requireNotNull(state.beginRendererWidth(ticket, next, context, 100L, scaleAllowed))
        val oldFrame = renderer(next, 3.281249, 2.625)
        assertTrue(oldFrame.coherentWith(next)) // Width/product alone would pass.
        assertNull(state.consumeRendererPair(attempt, context, 200L, next, scaleAllowed, oldFrame, oldFrame))
        assertFalse(state.canBeginRendererWidth(ticket, next))
    }

    @Test fun rendererKnownTargetSettlesWidthWithoutFabricatingAnyResizeCallback() {
        val state = rendererSeededPolicy(3.0)
        val narrow = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        assertTrue(state.canBeginRendererWidth(ticket, narrow))
        val context = rendererContext()
        val attempt = requireNotNull(state.beginRendererWidth(ticket, narrow, context, 100L, scaleAllowed))
        val observed = renderer(narrow, 2.4)
        val result = requireNotNull(state.consumeRendererPair(attempt, context, 200L, narrow, scaleAllowed, observed, observed))
        assertEquals(3.0, result.adjustment!!.targetScale, .000001)
        assertEquals(1.25f, result.adjustment!!.factor, .000001f)
    }

    @Test fun rendererInitialSeedRequiresActualCallbackAndNeverUsesRendererAsPreference() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        val context = rendererContext()
        assertNull(state.beginRendererInitial(scaleOwner, scaleInitial, context, 100L, scaleAllowed))
        state.observeScaleCallback(scaleOwner, 3.0, 3.0, scaleInitial)
        val attempt = requireNotNull(state.beginRendererInitial(scaleOwner, scaleInitial, context, 100L, scaleAllowed))
        val mismatched = renderer(scaleInitial, 3.281249)
        assertNull(state.consumeRendererPair(attempt, context, 200L, scaleInitial, scaleAllowed, mismatched, mismatched))
        assertNull(state.beginRendererInitial(scaleOwner, scaleInitial, context, 201L, scaleAllowed))
        val narrow = scaleInitial.copy(width = 864)
        val width = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        assertFalse(state.canBeginRendererWidth(width, narrow)) // No renderer-derived target.
    }

    @Test fun rendererUnknownPreferenceCannotUseOldSeedAfterAnyDensityTransition() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        state.viewportChanged(scaleOwner, scaleInitial.copy(dpi = 483))
        state.viewportChanged(scaleOwner, scaleInitial)
        val narrow = scaleInitial.copy(width = 864)
        val width = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        state.observeScaleCallback(scaleOwner, 2.625, 2.1, narrow)
        assertFalse(state.canBeginRendererWidth(width, narrow))
        assertNull(state.beginRendererWidth(width, narrow, rendererContext(), 100L, scaleAllowed))
        state.viewportChanged(scaleOwner, scaleInitial)
        state.observeScaleCallback(scaleOwner, 2.625, 2.625, scaleInitial)
        assertNull(state.beginRendererInitial(scaleOwner, scaleInitial, rendererContext(), 100L, scaleAllowed))
    }

    @Test fun rendererFirstSameDpiWidthOldSeedNeedsCoherentActualNewCallback() {
        for (coherent in listOf(false, true)) {
            val state = BrowserScaleContinuity()
            state.beginDocument(scaleOwner, scaleInitial)
            val narrow = scaleInitial.copy(width = 864)
            val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
            state.observeScaleCallback(scaleOwner, 2.625, 2.1, narrow)
            val context = rendererContext()
            val attempt = requireNotNull(state.beginRendererWidth(ticket, narrow, context, 100L, scaleAllowed))
            val observation = renderer(narrow, if (coherent) 2.1 else 2.2)
            val result = state.consumeRendererPair(attempt, context, 200L, narrow, scaleAllowed, observation, observation)
            if (coherent) {
                assertEquals(2.625, requireNotNull(result).adjustment!!.targetScale, .000001)
                assertTrue(result.preferenceAccepted)
            } else assertNull(result)
        }
    }

    @Test fun rendererLegacySeedWithoutRendererRatioCannotAuthorizeCrossDensityWork() {
        val state = seededScalePolicy()
        val next = scaleInitial.copy(width = 864, dpi = 483)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, next))
        state.observeScaleCallback(scaleOwner, 3.01875, 2.415, next)
        assertNull(state.beginRendererWidth(ticket, next, rendererContext(), 100L, scaleAllowed))
    }

    @Test fun rendererPostDensityPinchRejectsQueuedFloatAndKeepsRealPriorPreference() {
        val state = rendererSeededPolicy()
        val next = scaleInitial.copy(dpi = 483)
        state.viewportChanged(scaleOwner, next)
        state.viewportChanged(scaleOwner, scaleInitial)
        val pinch = requireNotNull(state.genuinePinchStarted(scaleOwner))
        state.observeScaleCallback(scaleOwner, 2.625, 3.773437, scaleInitial)
        val context = rendererContext()
        val attempt = requireNotNull(state.beginRendererPinch(pinch, scaleInitial, context, 100L, scaleAllowed))
        val current = renderer(scaleInitial, 3.281249)
        assertNull(state.consumeRendererPair(attempt, context, 200L, scaleInitial, scaleAllowed, current, current))
        assertNull(state.beginRendererPinch(pinch, scaleInitial, context, 201L, scaleAllowed))
        val narrow = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        val width = requireNotNull(state.beginRendererWidth(ticket, narrow, context, 300L, scaleAllowed))
        val observed = renderer(narrow, 2.1)
        assertEquals(2.625, requireNotNull(state.consumeRendererPair(width, context, 400L,
            narrow, scaleAllowed, observed, observed)).adjustment!!.targetScale, .000001)
    }

    @Test fun rendererGenuinePinchAcceptsFreshCoherentActualCallbackAfterDensityTransition() {
        val state = rendererSeededPolicy()
        state.viewportChanged(scaleOwner, scaleInitial.copy(dpi = 483))
        state.viewportChanged(scaleOwner, scaleInitial)
        val pinch = requireNotNull(state.genuinePinchStarted(scaleOwner))
        assertNull(state.beginRendererPinch(pinch, scaleInitial, rendererContext(), 100L, scaleAllowed))
        state.observeScaleCallback(scaleOwner, 2.625, 3.281249, scaleInitial)
        val context = rendererContext()
        val attempt = requireNotNull(state.beginRendererPinch(pinch, scaleInitial, context, 100L, scaleAllowed))
        val observed = renderer(scaleInitial, 3.281249)
        assertTrue(requireNotNull(state.consumeRendererPair(attempt, context, 200L,
            scaleInitial, scaleAllowed, observed, observed)).preferenceAccepted)
        val narrow = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        val width = requireNotNull(state.beginRendererWidth(ticket, narrow, context, 300L, scaleAllowed))
        val smaller = renderer(narrow, 2.1)
        assertEquals(3.281249, requireNotNull(state.consumeRendererPair(width, context, 400L,
            narrow, scaleAllowed, smaller, smaller)).adjustment!!.targetScale, .000001)
    }

    @Test fun rendererMalformedUnstableOrMismatchedPairConsumesWithoutRetry() {
        val cases = listOf<BrowserScaleContinuity.RendererObservation?>(null,
            BrowserScaleContinuity.RendererObservation(Double.NaN, 2.625, .8),
            BrowserScaleContinuity.RendererObservation(864.0 / 2.1, Double.POSITIVE_INFINITY, .8),
            BrowserScaleContinuity.RendererObservation(864.0 / 2.1, 2.625, 0.0),
            BrowserScaleContinuity.RendererObservation(1_000_001.0, 2.625, .8),
            BrowserScaleContinuity.RendererObservation(500.0, 2.625, .8),
            BrowserScaleContinuity.RendererObservation(864.0 / 2.2, 2.625, 2.2 / 2.625))
        for (bad in cases) {
            val state = rendererSeededPolicy()
            val narrow = scaleInitial.copy(width = 864)
            val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
            val context = rendererContext()
            val attempt = requireNotNull(state.beginRendererWidth(ticket, narrow, context, 100L, scaleAllowed))
            assertNull(state.consumeRendererPair(attempt, context, 200L, narrow, scaleAllowed, renderer(narrow, 2.1), bad))
            assertNull(state.consumeRendererPair(attempt, context, 201L, narrow, scaleAllowed, renderer(narrow, 2.1), renderer(narrow, 2.1)))
            assertNull(state.beginRendererWidth(ticket, narrow, context, 201L, scaleAllowed))
        }
    }

    @Test fun rendererNewActualCallbackBetweenReadsRefusesRatherThanRelabelsObservation() {
        val state = rendererSeededPolicy()
        val narrow = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        val context = rendererContext()
        val attempt = requireNotNull(state.beginRendererWidth(ticket, narrow, context, 100L, scaleAllowed))
        state.observeScaleCallback(scaleOwner, 2.625, 2.1, narrow)
        assertFalse(state.rendererAttemptCurrent(attempt, context, 200L, narrow, scaleAllowed))
        val observed = renderer(narrow, 2.1)
        assertNull(state.consumeRendererPair(attempt, context, 200L, narrow, scaleAllowed, observed, observed))
    }

    @Test fun rendererNativeEpochNavigationDeadlineAndEveryEligibilityGuardRefuse() {
        val blocked = listOf(scaleAllowed.copy(visible = false), scaleAllowed.copy(resumed = false),
            scaleAllowed.copy(privacyActive = false), scaleAllowed.copy(mainDocument = false),
            scaleAllowed.copy(popupFree = false), scaleAllowed.copy(preparationIdle = false), scaleAllowed.copy(chooserIdle = false))
        for (reason in 0..11) {
            val state = rendererSeededPolicy()
            val narrow = scaleInitial.copy(width = 864)
            val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
            val context = rendererContext()
            val attempt = requireNotNull(state.beginRendererWidth(ticket, narrow, context, 100L, scaleAllowed))
            val supplied = when (reason) {
                7 -> context.copy(nativeGeneration = 11L)
                8 -> context.copy(navigationEpoch = 21L)
                9 -> context.copy(deadlineUptime = 2_001L)
                else -> context
            }
            val now = when (reason) { 10 -> 2_000L; 11 -> -1L; else -> 200L }
            val observed = renderer(narrow, 2.1)
            assertNull(state.consumeRendererPair(attempt, supplied, now, narrow,
                blocked.getOrNull(reason) ?: scaleAllowed, observed, observed))
        }
    }

    @Test fun rendererInputOwnerGeometryOrDensityChangeBetweenReadsRetiresAttempt() {
        for (reason in 0..4) {
            val state = rendererSeededPolicy()
            val narrow = scaleInitial.copy(width = 864)
            val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
            val context = rendererContext()
            val attempt = requireNotNull(state.beginRendererWidth(ticket, narrow, context, 100L, scaleAllowed))
            when (reason) {
                0 -> state.genuineInput(scaleOwner)
                1 -> state.beginDocument(scaleOwner.copy(documentGeneration = 2L), narrow)
                2 -> state.viewportChanged(scaleOwner, narrow.copy(width = 865))
                3 -> state.viewportChanged(scaleOwner, narrow.copy(dpi = 483))
                4 -> state.continueHeightChange(scaleOwner, ticket, narrow.copy(height = 1100), scaleAllowed, true)
            }
            val observed = renderer(narrow, 2.1)
            assertNull(state.consumeRendererPair(attempt, context, 200L, narrow, scaleAllowed, observed, observed))
        }
    }

    @Test fun rendererHeightBeforePairKeepsWidthDeadlineButAfterPairCannotStartThirdRead() {
        val state = rendererSeededPolicy()
        val narrow = scaleInitial.copy(width = 864)
        val width = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        val shorter = narrow.copy(height = 1100)
        val continued = requireNotNull(state.continueHeightChange(scaleOwner, width, shorter, scaleAllowed, true))
        val context = rendererContext()
        val attempt = requireNotNull(state.beginRendererWidth(continued, shorter, context, 100L, scaleAllowed))
        val again = shorter.copy(height = 1000)
        val reticket = requireNotNull(state.continueHeightChange(scaleOwner, continued, again, scaleAllowed, true))
        assertFalse(state.canBeginRendererWidth(reticket, again))
        assertNull(state.consumeRendererPair(attempt, context, 200L, shorter,
            scaleAllowed, renderer(shorter, 2.1), renderer(shorter, 2.1)))
    }

    @Test fun rendererClampResultCannotOverwritePreferredTargetForNextWidth() {
        val state = rendererSeededPolicy(3.0)
        val narrow = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        val context = rendererContext()
        val attempt = requireNotNull(state.beginRendererWidth(ticket, narrow, context, 100L, scaleAllowed))
        val observed = renderer(narrow, 2.4)
        assertEquals(3.0, requireNotNull(state.consumeRendererPair(attempt, context, 200L,
            narrow, scaleAllowed, observed, observed)).adjustment!!.targetScale, .000001)
        state.observeScaleCallback(scaleOwner, 2.4, .1, narrow)
        val next = scaleInitial.copy(width = 1296)
        val width = requireNotNull(state.viewportChanged(scaleOwner, next))
        val nextAttempt = requireNotNull(state.beginRendererWidth(width, next, context, 300L, scaleAllowed))
        val clamped = renderer(next, .2)
        assertEquals(3.0, requireNotNull(state.consumeRendererPair(nextAttempt, context, 400L,
            next, scaleAllowed, clamped, clamped)).adjustment!!.targetScale, .000001)
    }

    @Test fun rendererPageZoomRatioChangeRefusesWithoutRelearningTarget() {
        val state = rendererSeededPolicy()
        val narrow = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        val context = rendererContext()
        val attempt = requireNotNull(state.beginRendererWidth(ticket, narrow, context, 100L, scaleAllowed))
        val pageZoom = renderer(narrow, 2.1, 2.7)
        assertTrue(pageZoom.coherentWith(narrow))
        assertNull(state.consumeRendererPair(attempt, context, 200L, narrow, scaleAllowed, pageZoom, pageZoom))
    }

    @Test fun rendererUnknownOrMalformedNativeDeadlineCannotStartAnyMeasurement() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        state.observeScaleCallback(scaleOwner, 2.625, 2.625, scaleInitial)
        for (context in listOf(rendererContext(100L), rendererContext(2_101L),
            rendererContext().copy(nativeGeneration = -1L), rendererContext().copy(navigationEpoch = -1L))) {
            assertNull(state.beginRendererInitial(scaleOwner, scaleInitial, context, 100L, scaleAllowed))
        }
    }

    @Test fun rendererStaleOrDuplicateAttemptCannotConsumeSuccessorWidth() {
        val state = rendererSeededPolicy()
        val narrow = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        val context = rendererContext()
        val stale = requireNotNull(state.beginRendererWidth(ticket, narrow, context, 100L, scaleAllowed))
        val wide = scaleInitial.copy(width = 1296)
        val newer = requireNotNull(state.viewportChanged(scaleOwner, wide))
        val current = requireNotNull(state.beginRendererWidth(newer, wide, context, 200L, scaleAllowed))
        val old = renderer(narrow, 2.1)
        assertNull(state.consumeRendererPair(stale, context, 300L, narrow, scaleAllowed, old, old))
        assertTrue(state.rendererAttemptCurrent(current, context, 300L, wide, scaleAllowed))
        val observed = renderer(wide, 3.15)
        assertEquals(2.625, requireNotNull(state.consumeRendererPair(current, context, 400L,
            wide, scaleAllowed, observed, observed)).adjustment!!.targetScale, .000001)
        assertNull(state.consumeRendererPair(current, context, 401L, wide, scaleAllowed, observed, observed))
    }

    // Shipping R2 explicitly permits renderer-initial presentation provenance.
    // R1's 18 callback-initial cases above remain unchanged reference cases.
    private fun rendererInitialPolicy(): BrowserScaleContinuity = BrowserScaleContinuity().also {
        it.beginDocument(scaleOwner, scaleInitial)
        val window = requireNotNull(it.openRendererInitialWindow(scaleOwner, scaleInitial, 100L, scaleAllowed))
        val context = rendererContext(window.deadlineUptime)
        val attempt = requireNotNull(it.beginRendererInitialPreference(window, scaleInitial, context, 250L, scaleAllowed))
        val observation = renderer(scaleInitial, 2.625)
        val decision = requireNotNull(it.consumeRendererPair(attempt, context, 300L,
            scaleInitial, scaleAllowed, observation, observation))
        assertTrue(decision.preferenceAccepted)
        assertEquals(BrowserScaleContinuity.PreferenceSource.RENDERER_INITIAL, decision.preferenceSource)
        assertNull(decision.adjustment)
    }

    @Test fun rendererInitialWithoutAnyNativeCallbackSupportsObservedFoldAndReturn() {
        val state = rendererInitialPolicy() // No observeScaleCallback call before fold.
        val outbound = scaleInitial.copy(width = 864, dpi = 483)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, outbound))
        state.observeScaleCallback(scaleOwner, 3.01875, 2.415, outbound)
        val context = rendererContext()
        val attempt = requireNotNull(state.beginRendererWidth(ticket, outbound, context, 100L, scaleAllowed))
        val current = renderer(outbound, 2.415, 3.01875)
        val result = requireNotNull(state.consumeRendererPair(attempt, context, 200L, outbound, scaleAllowed, current, current))
        assertEquals(3.01875, result.adjustment!!.targetScale, .000001)
        assertEquals(BrowserScaleContinuity.PreferenceSource.RENDERER_INITIAL, result.preferenceSource)
        assertFalse(result.preferenceAccepted)
        val returning = scaleInitial.copy(height = 1416)
        val returned = requireNotNull(state.viewportChanged(scaleOwner, returning))
        state.observeScaleCallback(scaleOwner, 2.263473, 3.773437, returning)
        val back = requireNotNull(state.beginRendererWidth(returned, returning, context, 300L, scaleAllowed))
        val rendererNow = renderer(returning, 3.281249)
        val restored = requireNotNull(state.consumeRendererPair(back, context, 400L, returning, scaleAllowed, rendererNow, rendererNow))
        assertEquals(.8f, restored.adjustment!!.factor, .000001f)
        assertEquals(2.625, restored.adjustment!!.targetScale, .000001)
        assertEquals(BrowserScaleContinuity.PreferenceSource.RENDERER_INITIAL, restored.preferenceSource)
    }

    @Test fun rendererInitialRepeatedReadyAndPreReadHeightsKeepOneOriginalDeadline() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        val window = requireNotNull(state.openRendererInitialWindow(scaleOwner, scaleInitial, 100L, scaleAllowed))
        assertEquals(2100L, window.deadlineUptime)
        assertTrue(window === state.openRendererInitialWindow(scaleOwner, scaleInitial, 200L, scaleAllowed))
        val shorter = scaleInitial.copy(height = 1100)
        assertNull(state.viewportChanged(scaleOwner, shorter))
        val shortest = shorter.copy(height = 1000)
        assertNull(state.viewportChanged(scaleOwner, shortest))
        assertTrue(window === state.openRendererInitialWindow(scaleOwner, shortest, 1000L, scaleAllowed))
        assertEquals(2100L, window.deadlineUptime)
        val context = rendererContext(window.deadlineUptime)
        val attempt = requireNotNull(state.beginRendererInitialPreference(window, shortest, context, 1100L, scaleAllowed))
        val current = renderer(shortest, 2.625)
        assertTrue(requireNotNull(state.consumeRendererPair(attempt, context, 1200L,
            shortest, scaleAllowed, current, current)).preferenceAccepted)
        assertNull(state.openRendererInitialWindow(scaleOwner, shortest, 1300L, scaleAllowed))
    }

    @Test fun rendererInitialDpiTransitionBeforeReadPermanentlyRetiresOpportunity() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        val window = requireNotNull(state.openRendererInitialWindow(scaleOwner, scaleInitial, 100L, scaleAllowed))
        state.viewportChanged(scaleOwner, scaleInitial.copy(dpi = 483))
        state.viewportChanged(scaleOwner, scaleInitial)
        assertNull(state.beginRendererInitialPreference(window, scaleInitial,
            rendererContext(window.deadlineUptime), 200L, scaleAllowed))
        assertNull(state.openRendererInitialWindow(scaleOwner, scaleInitial, 300L, scaleAllowed))
    }

    @Test fun rendererInitialInputOwnerWidthOrBlockedEligibilityCannotPublish() {
        for (reason in 0..4) {
            val state = BrowserScaleContinuity()
            state.beginDocument(scaleOwner, scaleInitial)
            val window = requireNotNull(state.openRendererInitialWindow(scaleOwner, scaleInitial, 100L, scaleAllowed))
            when (reason) {
                0 -> state.genuineInput(scaleOwner)
                1 -> state.beginDocument(scaleOwner.copy(documentGeneration = 2L), scaleInitial)
                2 -> state.viewportChanged(scaleOwner, scaleInitial.copy(width = 864))
            }
            val allowed = when(reason) { 3 -> scaleAllowed.copy(preparationIdle = false); 4 -> scaleAllowed.copy(mainDocument = false); else -> scaleAllowed }
            assertNull(state.beginRendererInitialPreference(window, scaleInitial,
                rendererContext(window.deadlineUptime), 200L, allowed))
        }
    }

    @Test fun rendererInitialHeightDuringBegunPairAbortsWithoutQueryRestart() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        val window = requireNotNull(state.openRendererInitialWindow(scaleOwner, scaleInitial, 100L, scaleAllowed))
        val context = rendererContext(window.deadlineUptime)
        val attempt = requireNotNull(state.beginRendererInitialPreference(window, scaleInitial, context, 250L, scaleAllowed))
        val shorter = scaleInitial.copy(height = 1100)
        state.viewportChanged(scaleOwner, shorter)
        val current = renderer(scaleInitial, 2.625)
        assertNull(state.consumeRendererPair(attempt, context, 300L, scaleInitial, scaleAllowed, current, current))
        assertNull(state.openRendererInitialWindow(scaleOwner, shorter, 400L, scaleAllowed))
    }

    @Test fun rendererInitialMalformedPairCannotRetryFromRepeatedReady() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        val window = requireNotNull(state.openRendererInitialWindow(scaleOwner, scaleInitial, 100L, scaleAllowed))
        val context = rendererContext(window.deadlineUptime)
        val attempt = requireNotNull(state.beginRendererInitialPreference(window, scaleInitial, context, 250L, scaleAllowed))
        assertNull(state.consumeRendererPair(attempt, context, 300L, scaleInitial, scaleAllowed, renderer(scaleInitial, 2.625), null))
        assertNull(state.consumeRendererPair(attempt, context, 301L, scaleInitial, scaleAllowed,
            renderer(scaleInitial, 2.625), renderer(scaleInitial, 2.625)))
        assertNull(state.openRendererInitialWindow(scaleOwner, scaleInitial, 400L, scaleAllowed))
    }

    @Test fun rendererInitialActualCallbackArrivingBetweenReadsInvalidatesPair() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        val window = requireNotNull(state.openRendererInitialWindow(scaleOwner, scaleInitial, 100L, scaleAllowed))
        val context = rendererContext(window.deadlineUptime)
        val attempt = requireNotNull(state.beginRendererInitialPreference(window, scaleInitial, context, 250L, scaleAllowed))
        state.observeScaleCallback(scaleOwner, 2.625, 2.625, scaleInitial)
        assertFalse(state.rendererAttemptCurrent(attempt, context, 300L, scaleInitial, scaleAllowed))
        val current = renderer(scaleInitial, 2.625)
        assertNull(state.consumeRendererPair(attempt, context, 300L, scaleInitial, scaleAllowed, current, current))
    }

    @Test fun rendererInitialCannotOverwriteExistingPreferenceAfterProgrammaticClamp() {
        val state = rendererInitialPolicy()
        state.observeScaleCallback(scaleOwner, 2.625, .1, scaleInitial)
        assertNull(state.openRendererInitialWindow(scaleOwner, scaleInitial, 500L, scaleAllowed))
        val narrow = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        val context = rendererContext()
        val attempt = requireNotNull(state.beginRendererWidth(ticket, narrow, context, 100L, scaleAllowed))
        val current = renderer(narrow, .2)
        assertEquals(2.625, requireNotNull(state.consumeRendererPair(attempt, context, 200L,
            narrow, scaleAllowed, current, current)).adjustment!!.targetScale, .000001)
    }

    @Test fun rendererInitialExpiredOrExtendedDeadlineCannotReopenOpportunity() {
        val state = BrowserScaleContinuity()
        state.beginDocument(scaleOwner, scaleInitial)
        val window = requireNotNull(state.openRendererInitialWindow(scaleOwner, scaleInitial, 100L, scaleAllowed))
        assertNull(state.beginRendererInitialPreference(window, scaleInitial,
            rendererContext(window.deadlineUptime + 1L), 250L, scaleAllowed))
        assertNull(state.openRendererInitialWindow(scaleOwner, scaleInitial, 2100L, scaleAllowed))
        assertNull(state.beginRendererInitialPreference(window, scaleInitial,
            rendererContext(window.deadlineUptime), 2100L, scaleAllowed))
        assertNull(state.openRendererInitialWindow(scaleOwner, scaleInitial, 2200L, scaleAllowed))
    }

    @Test fun rendererInitialCanBeReplacedOnlyByFreshCoherentGenuinePinchPreference() {
        val state = rendererInitialPolicy()
        val pinch = requireNotNull(state.genuinePinchStarted(scaleOwner))
        state.observeScaleCallback(scaleOwner, 2.625, 3.0, scaleInitial)
        val context = rendererContext()
        val attempt = requireNotNull(state.beginRendererPinch(pinch, scaleInitial, context, 100L, scaleAllowed))
        val current = renderer(scaleInitial, 3.0)
        val result = requireNotNull(state.consumeRendererPair(attempt, context, 200L, scaleInitial, scaleAllowed, current, current))
        assertEquals(BrowserScaleContinuity.PreferenceSource.ACTUAL_GENUINE_PINCH, result.preferenceSource)
        val narrow = scaleInitial.copy(width = 864)
        val ticket = requireNotNull(state.viewportChanged(scaleOwner, narrow))
        val width = requireNotNull(state.beginRendererWidth(ticket, narrow, context, 300L, scaleAllowed))
        val reduced = renderer(narrow, 2.4)
        val corrected = requireNotNull(state.consumeRendererPair(width, context, 400L, narrow, scaleAllowed, reduced, reduced))
        assertEquals(3.0, corrected.adjustment!!.targetScale, .000001)
        assertEquals(BrowserScaleContinuity.PreferenceSource.ACTUAL_GENUINE_PINCH, corrected.preferenceSource)
    }

}
