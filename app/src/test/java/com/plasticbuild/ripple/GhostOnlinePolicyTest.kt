package com.plasticbuild.ripple

import android.util.Base64
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

/** Real approval/source/media adapters with synthetic retrieval and local summaries; no network or JNI. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class GhostOnlinePolicyTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }
    private fun invocation(history: List<LumoMessage>, phase: AssistantHelpPhase = AssistantHelpPhase.ANSWER) =
        AssistantHelpInvocation(ChatProvider.LUMO, history, "Answer.", false, false, phase)

    @Test fun privateSearchPlanIgnoresGooglePreferenceAndSearxConfigurationWithoutChangingOrdinarySettings() = runBlocking {
        EngineSupport.setEnabled(app,"Google",true)
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        OnlineSourceSettings.setEnabled(app, OnlineSource.SEARXNG, true)
        OnlineSourceSettings.setPreferPrivacy(app, false)
        val before = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val called = mutableListOf<OnlineSource>(); var approvals = 0
        GhostOnlinePolicy.run(true, { request ->
            approvals++
            assertEquals(listOf(OnlineSource.BRAVE, OnlineSource.DUCKDUCKGO), request.sources)
            assertTrue(request.disclosure.contains("IP address"))
            true
        }) {
            val report = OnlineSourceSearch.lookup(app, "Synthetic question", fetch = { source, _ -> called += source; emptyList() })
            assertEquals(listOf(OnlineSource.BRAVE, OnlineSource.DUCKDUCKGO), report.attempts.map { it.source })
        }
        assertEquals(listOf(OnlineSource.BRAVE, OnlineSource.DUCKDUCKGO), called)
        assertEquals(1, approvals)
        assertEquals(OnlineSource.GOOGLE, OnlineSourceSettings.plan(app).first())
        assertEquals(before, app.getSharedPreferences("circle_custom", 0).all)
    }

    @Test fun explicitlyNamedGoogleAndSearxFailBeforeApprovalOrAnySearchOrWeatherRequest() = runBlocking {
        OnlineSourceSettings.setEnabled(app, OnlineSource.SEARXNG, true)
        for (source in listOf(OnlineSource.GOOGLE, OnlineSource.SEARXNG)) {
            GhostOnlinePolicy.run(true, { error("Blocked source must not ask to send") }) {
                val result = runCatching { OnlineSourceSearch.lookup(app, "Question", source,
                    fetch = { _, _ -> error("Blocked source dispatched") }) }
                if (source.retired) {
                    // Removal is an explicit zero-request report, including in Ghost mode.
                    val report = result.getOrThrow()
                    assertTrue(report.results.isEmpty())
                    assertEquals(0, report.attempts.single().requests)
                    assertTrue(report.attempts.single().detail.contains("removed"))
                } else {
                    val lookupFailure = result.exceptionOrNull()
                    assertTrue(lookupFailure is IOException)
                    assertTrue(lookupFailure!!.message!!.contains(source.title))
                }
                val history = listOf(LumoMessage("user", "Search ${source.title} for my local weather"))
                val toolsFailure = runCatching { AssistantOnlineTools.prepare(app, history, invocation(history), null, {}, {},
                    weather = { _, _ -> error("Blocked source must be checked before location or weather") },
                    search = { _, _ -> error("Blocked source dispatched") }) }.exceptionOrNull()
                assertTrue(toolsFailure is IOException)
            }
        }
    }

    @Test fun deniedSearchAndLocalOnlyNeverReachRetrieval() = runBlocking {
        var approvals = 0
        GhostOnlinePolicy.run(true, { approvals++; false }) {
            assertTrue(runCatching { OnlineSourceSearch.lookup(app, "Private query", fetch = { _, _ -> error("Denied search sent") }) }
                .exceptionOrNull() is IOException)
        }
        assertEquals(1, approvals)
        ChatRoutingSettings.setLocalOnly(app, true)
        GhostOnlinePolicy.run(true, { error("Local only must not prompt") }) {
            assertTrue(runCatching { OnlineSourceSearch.lookup(app, "Private query", fetch = { _, _ -> error("Local only sent") }) }
                .exceptionOrNull() is IOException)
        }
    }

    @Test fun approvalsAreSharedOnlyWithinOneExactTurnQueryAndPlan() = runBlocking {
        var approvals = 0
        repeat(2) { turn ->
            GhostOnlinePolicy.run(true, { approvals++; true }) {
                repeat(2) { OnlineSourceSearch.lookup(app, "Same query", OnlineSource.BRAVE, fetch = { _, _ -> emptyList() }) }
                assertEquals(turn * 2 + 1, approvals)
                OnlineSourceSearch.lookup(app, "Different query", OnlineSource.BRAVE, fetch = { _, _ -> emptyList() })
            }
        }
        assertEquals(4, approvals)
    }

    @Test fun settingsChangedWhileWarningWasOpenCannotUseTheOldPermission() = runBlocking {
        GhostOnlinePolicy.run(true, {
            OnlineSourceSettings.setEnabled(app, OnlineSource.DUCKDUCKGO, false)
            true
        }) {
            val failure = runCatching { OnlineSourceSearch.lookup(app, "Question", fetch = { _, _ -> error("Stale plan sent") }) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertTrue(failure!!.message!!.contains("settings changed"))
        }
    }

    @Test fun cancellationWhileWarningIsOpenCannotDispatchAfterALateApproval() = runBlocking {
        val entered = CompletableDeferred<Unit>(); val approval = CompletableDeferred<Boolean>()
        var sent = false
        val owner = launch {
            GhostOnlinePolicy.run(true, { entered.complete(Unit); approval.await() }) {
                OnlineSourceSearch.lookup(app, "Private query", fetch = { _, _ -> sent = true; emptyList() })
            }
        }
        entered.await(); owner.cancelAndJoin(); approval.complete(true)
        assertFalse(sent)
    }

    @Test fun settingsChangedDuringRetrievalCannotContinueTheApprovedPlanOrReadResultPages() = runBlocking {
        val sent = mutableListOf<OnlineSource>()
        GhostOnlinePolicy.run(true, { true }) {
            val failure = runCatching { OnlineSourceSearch.lookup(app, "Question", readPages = true,
                fetch = { source, _ ->
                    sent += source
                    OnlineSourceSettings.setEnabled(app, OnlineSource.DUCKDUCKGO, false)
                    listOf(OnlineSearchResult(source, "Synthetic", "https://example.test/page"))
                }, reader = { error("Retired permission must not read pages") }) }.exceptionOrNull()
            assertTrue(failure is CancellationException)
        }
        assertEquals(listOf(OnlineSource.BRAVE), sent)
    }

    @Test fun publicPageTransportCarriesExactGhostGrantThroughItsRedirectCheckpoints() = runBlocking {
        GhostOnlinePolicy.run(true, { true }) {
            val grant = requireNotNull(GhostOnlinePolicy.requireSearch(app, "Question"))
            var connections = 0
            val failure = runCatching {
                OnlineSourceSearch.readPage(app, OnlineSearchResult(OnlineSource.BRAVE, "Synthetic", "https://example.test/page"),
                    approved = { OnlineSourceSettings.fingerprint(app) == grant.fingerprint },
                    transport = { _, allowed ->
                        assertTrue(allowed()); connections++
                        OnlineSourceSettings.setEnabled(app, OnlineSource.DUCKDUCKGO, false)
                        if (!allowed()) throw CancellationException("Revoked before redirected connection")
                        connections++; error("A redirect must not connect after permission changed")
                    })
            }.exceptionOrNull()
            assertTrue(failure is CancellationException); assertEquals(1, connections)
        }
    }

    @Test fun onlinePrimarySearchNeedsWarningButPlainTextPrimaryNeedsNoExtraConfirmation() = runBlocking {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        var approvals = 0; var searches = 0
        GhostOnlinePolicy.run(true, { approvals++; true }) {
            val ordinary = listOf(LumoMessage("user", "Say hello"))
            val plain = AssistantOnlineTools.prepare(app, ordinary, invocation(ordinary), null, {}, {},
                search = { _, _ -> error("Plain question must not search") })
            assertEquals(0, approvals); assertFalse(plain.allowWebSearch)
            val explicit = listOf(LumoMessage("user", "Search Brave for a synthetic question"))
            val searched = AssistantOnlineTools.prepare(app, explicit, invocation(explicit), null, {}, {},
                search = { query, source ->
                    assertEquals(1, approvals); assertEquals("a synthetic question", query); assertEquals(OnlineSource.BRAVE, source)
                    searches++; OnlineSearchReport(emptyList(), listOf(OnlineSearchAttempt(OnlineSource.BRAVE, 0, 1)))
                })
            assertFalse(searched.allowWebSearch)
            assertFalse(searched.prompt.contains("Use your own live tools"))
            assertTrue(searched.prompt.contains("Do not use provider-owned search"))
        }
        assertEquals(1, approvals); assertEquals(1, searches)
    }

    @Test fun globalAlwaysAllowCannotAuthorizeGhostHelperAndHeadlessGhostFailsClosed() = runBlocking {
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        var approvals = 0
        GhostOnlinePolicy.run(true, { true }) {
            assertTrue(runCatching { OnlineHelpConsent.requireApproval(app, ChatProvider.LUMO, null) }.exceptionOrNull() is IOException)
            repeat(2) { OnlineHelpConsent.requireApproval(app, ChatProvider.LUMO) { approvals++; true } }
        }
        assertEquals(2, approvals); assertFalse(AssistantHelpSettings.askBeforeOnline(app))
    }

    @Test fun suppliedEraseAndSavedAskOffCannotBypassGhostPhotoWarningOrOriginalRemoval() = runBlocking {
        OnlineMediaSettings.setMode(app, OnlineMediaMode.ERASE_METADATA)
        OnlineMediaSettings.setAskEveryTime(app, false)
        val photo = Base64.encodeToString(PhotoPrivacyFixtures.privateComment(), Base64.NO_WRAP)
        val first = LumoMessage("user", "Earlier photo", listOf(LumoAttachment("PRIVATE.jpg", listOf(LumoImage(photo)))))
        val history = listOf(first, LumoMessage("assistant", "Earlier answer"), LumoMessage("user", "Explain the earlier photo again"))
        var approvals = 0
        GhostOnlinePolicy.run(true, { error("Photo assistance is not a web search") }) {
            val request = OnlineMediaRequest(app, OnlineMediaMode.ERASE_METADATA) { approvals++; OnlineMediaMode.LOCAL_DESCRIPTION }
            val mode = request.resolve(history)
            assertEquals(OnlineMediaMode.LOCAL_DESCRIPTION, mode)
            assertEquals(mode, request.resolve(history)); assertEquals(1, approvals)
            val sanitizer = PrivacyAttachmentSanitizer()
            val prepared = OnlineMediaProcessing.prepare(app, history, "Answer.", mode) { input, prompt ->
                SnapshotContextInput(sanitizer.transform(input, "synthetic-local-model") { PrivacyAttachmentSummary("A blue circle.") }, prompt)
            }
            assertTrue(prepared.history.all { it.attachments.isEmpty() })
            assertEquals(photo, first.attachments.single().images.single().jpeg)
            val wire = LumoProtocol.payload(prepared.history, systemPrompt = prepared.systemPrompt, visualSearchPrompt = false,
                allowWebSearch = GhostOnlinePolicy.providerWebSearch(true)).toString()
            assertFalse(wire.contains(photo)); assertFalse(wire.contains("PRIVATE.jpg")); assertFalse(wire.contains("image_url"))
            assertTrue(wire.contains("A blue circle."))
            for (kind in listOf(ProviderKind.OPENAI, ProviderKind.GEMINI, ProviderKind.CLAUDE, ProviderKind.GROK, ProviderKind.OPENAI_COMPATIBLE)) {
                val record = ProviderRecord("custom_test", "Synthetic provider", kind, "chosen-model",
                    if (kind == ProviderKind.OPENAI_COMPATIBLE) "https://example.test/v1" else "")
                val payload = OnlineProviderProtocol.request(record, prepared.history, prepared.systemPrompt).bytes.toString(Charsets.UTF_8)
                assertFalse(kind.name, payload.contains(photo)); assertFalse(kind.name, payload.contains("PRIVATE.jpg"))
                assertTrue(kind.name, payload.contains("A blue circle."))
            }
        }
        assertEquals(OnlineMediaMode.ERASE_METADATA, OnlineMediaSettings.mode(app)); assertFalse(OnlineMediaSettings.askEveryTime(app))
    }

    @Test fun declinedPhotoOrFailedSummaryNeverFallsBackToRawPhotos() = runBlocking {
        val history = listOf(LumoMessage("user", "Photo", listOf(LumoAttachment("photo", listOf(LumoImage("raw-original"))))))
        GhostOnlinePolicy.run(true, { true }) {
            val declined = OnlineMediaRequest(app, OnlineMediaMode.ERASE_METADATA) { OnlineMediaMode.ERASE_METADATA }
            assertTrue(runCatching { declined.resolve(history) }.exceptionOrNull() is IOException)
            val missingUi = OnlineMediaRequest(app, OnlineMediaMode.LOCAL_DESCRIPTION)
            assertTrue(runCatching { missingUi.resolve(history) }.exceptionOrNull() is IOException)
            assertTrue(runCatching { OnlineMediaProcessing.prepare(app, history, "Answer", OnlineMediaMode.ERASE_METADATA) { _, _ ->
                throw IOException("Local model unavailable")
            } }.exceptionOrNull() is IOException)
            assertTrue(runCatching { OnlineMediaProcessing.prepare(app, history, "Answer", OnlineMediaMode.LOCAL_DESCRIPTION) { input, prompt ->
                SnapshotContextInput(input, prompt)
            } }.exceptionOrNull() is IOException)
        }
    }

    @Test fun eachRetryMustReapprovePhotosAndCancelledDescriptionCannotReturnLatePreparedInput() = runBlocking {
        val history = listOf(LumoMessage("user", "Photo", listOf(LumoAttachment("photo", listOf(LumoImage("raw-original"))))))
        var approvals = 0
        repeat(2) {
            GhostOnlinePolicy.run(true, { true }) {
                assertEquals(OnlineMediaMode.LOCAL_DESCRIPTION,
                    OnlineMediaRequest(app, OnlineMediaMode.ERASE_METADATA) { approvals++; OnlineMediaMode.LOCAL_DESCRIPTION }.resolve(history))
            }
        }
        assertEquals(2, approvals)
        val entered = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>(); var returned = false
        val owner = launch {
            GhostOnlinePolicy.run(true, { true }) {
                OnlineMediaProcessing.prepare(app, history, "Answer", OnlineMediaMode.ERASE_METADATA) { input, prompt ->
                    entered.complete(Unit); withContext(NonCancellable) { finish.await() }
                    SnapshotContextInput(input.map { it.copy(attachments = emptyList()) }, prompt)
                }
                returned = true
            }
        }
        entered.await(); owner.cancel(); finish.complete(Unit); owner.join()
        assertFalse(returned)
    }

    @Test fun ordinaryRequestsRetainTheirSourceAndPhotoChoicesAndGhostScopeDoesNotLeak() = runBlocking {
        EngineSupport.setEnabled(app, "Google", true)
        GhostOnlinePolicy.run(true, { true }) {
            assertFalse(GhostOnlinePolicy.providerWebSearch(true))
            assertEquals(0, LumoProtocol.payload(listOf(LumoMessage("user", "Hello")), allowWebSearch = GhostOnlinePolicy.providerWebSearch(true)).getJSONArray("tools").length())
            GhostOnlinePolicy.run(false, { error("Ordinary query must not acquire Ghost consent") }) {
                assertTrue(GhostOnlinePolicy.providerWebSearch(true))
                val request = OnlineMediaRequest(app, OnlineMediaMode.ERASE_METADATA)
                assertEquals(OnlineMediaMode.ERASE_METADATA, request.resolvePhotos())
                val seen = mutableListOf<OnlineSource>()
                OnlineSourceSearch.lookup(app, "Question", OnlineSource.GOOGLE, fetch = { source, _ -> seen += source; emptyList() })
                assertEquals(listOf(OnlineSource.GOOGLE), seen)
            }
            assertFalse(GhostOnlinePolicy.providerWebSearch(true))
        }
        assertFalse(GhostOnlinePolicy.active())
    }
}
