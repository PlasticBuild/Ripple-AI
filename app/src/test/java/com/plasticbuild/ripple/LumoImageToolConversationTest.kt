package com.plasticbuild.ripple

import android.content.Context
import android.os.Looper
import android.util.AtomicFile
import android.util.Base64
import java.io.File
import java.time.Duration
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Production Send, consent and publication. Encoded fixture pixels; no model or image transport. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [HostAtomicFile::class])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LumoImageToolConversationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val registry get() = File(app.noBackupFilesDir, "ai-providers.json")
    private val oldSecrets = ProviderRegistry.secrets
    private val conversations = mutableListOf<LumoConversation>()
    private data class Call(val provider: ChatProvider, val plan: LumoPhotoEditing.Plan, val sources: List<LumoAttachment>)
    private val calls = mutableListOf<Call>()
    private var modelCalls = 0
    private val generation = "Create an image of a blue paper boat"
    private val modification = "Modify with Lumo: replace the background with white"

    private fun onMain(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val task = scope.async(start = CoroutineStart.UNDISPATCHED) { block() }
        try {
            withTimeout(25_000) { while (!task.isCompleted) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); delay(5) } }
            task.await()
        } finally { scope.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    }
    @Before fun setup() = onMain {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
        AtomicFile(registry).delete()
        ProviderRegistry.secrets = object : ProviderSecretStore {
            override fun write(context: Context, id: String, secret: String) = Unit
            override fun read(context: Context, id: String): String? = error("Injected image route cannot read API credentials")
            override fun delete(context: Context, id: String) = Unit
        }
        ProviderRegistry.refresh(app)
        WorkspaceStore.commitSelection(app, WorkspaceSelection(false, WorkspaceId.DEFAULT)); WorkspaceStore.refresh(app)
        ChatHistoryStore.deleteAll(app)
        ChatRoutingSettings.setLocalOnly(app, false)
        AssistantHelpSettings.setOnlineEnabled(app, false); AssistantHelpSettings.setLocalEnabled(app, false)
        AssistantHelpSettings.setAskBeforeOnline(app, false)
        OnlineMediaSettings.setMode(app, OnlineMediaMode.ERASE_METADATA); OnlineMediaSettings.setAskEveryTime(app, false)
        calls.clear(); modelCalls = 0
    }
    @After fun cleanup() = onMain {
        conversations.forEach { owner -> owner.messages.flatMap { it.attachments }.forEach(LumoAttachment::discard); owner.close() }
        ChatHistoryStore.deleteAll(app)
        AtomicFile(registry).delete(); ProviderRegistry.secrets = oldSecrets; ProviderRegistry.refresh(app)
    }
    private fun photo(name: String = "PRIVATE-LOCATION.jpg", encoded: String =
        Base64.encodeToString(PhotoPrivacyFixtures.privateComment(), Base64.NO_WRAP)) = LumoAttachment(name, listOf(LumoImage(encoded)))
    private fun output() = listOf(LumoAttachment("Image fixture.jpg", listOf(LumoImage(PhotoPrivacyFixtures.JPEG))))
    private fun conversation(ghost: Boolean = false, selection: String? = null, reference: Boolean = false,
        allowModel: Boolean = false,
        tool: (suspend (Context, ChatProvider, LumoPhotoEditing.Plan, List<LumoAttachment>) -> List<LumoAttachment>)? = null): LumoConversation =
        LumoConversation(app, selection, null, homeChat = true, provider = ChatProvider.LOCAL, ghost = ghost,
            workspaceId = WorkspaceId.DEFAULT, selectedTextSearch = reference,
            completion = ChatCompletionBackend { _, _, _, _, _ -> modelCalls++; check(allowModel) { "Image tools cannot invoke ordinary chat inference" }; "Reference explanation fixture." },
            imageTool = { context, provider, plan, sources ->
                calls += Call(provider, plan, sources)
                tool?.invoke(context, provider, plan, sources) ?: output()
            }).also { conversations += it }
    private suspend fun finished(owner: LumoConversation) = withTimeout(10_000) { while (owner.busy) delay(1) }
    private suspend fun onlineApproval(owner: LumoConversation): Long = withTimeout(10_000) {
        while (owner.onlineConsentToken == null) { check(owner.busy) { owner.error ?: "No online approval was requested" }; delay(1) }
        requireNotNull(owner.onlineConsentToken)
    }
    private suspend fun mediaApproval(owner: LumoConversation): Long = withTimeout(10_000) {
        while (owner.mediaConsentToken == null) { check(owner.busy) { owner.error ?: "No photo approval was requested" }; delay(1) }
        requireNotNull(owner.mediaConsentToken)
    }
    private fun assertNoOutput(owner: LumoConversation) {
        assertEquals(0, modelCalls); assertTrue(owner.messages.none { it.role == "assistant" })
    }
    private suspend fun custom() = ProviderRegistry.addOnline(app, "Image fixture", ProviderKind.OPENAI,
        "chat-fixture-model", "fixture-api-key")

    @Test fun generationSendsOnlyTheNewPromptAndNoEarlierPrivatePhotoOrChat() = onMain {
        val earlier = photo()
        val owner = conversation()
        owner.restore(listOf(LumoMessage("user", "SECRET historical conversation", listOf(earlier)), LumoMessage("assistant", "SECRET previous response")), "")
        OnlineMediaSettings.setAskEveryTime(app, true)
        assertTrue(owner.send(generation)); finished(owner)
        assertNull(owner.error); assertEquals(0, modelCalls); assertFalse(owner.mediaConsentPending)
        val call = calls.single()
        assertEquals(ChatProvider.LUMO, call.provider); assertEquals(LumoPhotoEditing.Operation.GENERATE, call.plan.operation)
        assertEquals("a blue paper boat", call.plan.prompt); assertTrue(call.sources.isEmpty())
        assertSame(earlier, owner.messages.first().attachments.single())
        assertEquals(listOf(LumoPhotoEditing.NAME), owner.messages.last().tools)
        assertFalse(AssistantHelpSettings.onlineEnabled(app))
    }

    @Test fun generationWithCurrentAttachmentsFailsWithoutUploadingOrReinterpretingThem() = onMain {
        val owner = conversation(); val file = LumoAttachment("private.txt", text = "SECRET current file")
        assertTrue(owner.stageAttachment { file }); assertTrue(owner.send(generation)); finished(owner)
        assertNoOutput(owner); assertTrue(calls.isEmpty()); assertNotNull(owner.error)
        assertSame(file, owner.messages.single().attachments.single()); assertNull(owner.onlineConsentToken)
    }

    @Test fun namingLumoOverridesTheCustomGenerationRecipientWithoutChangingItsSavedSelection() = onMain {
        val custom = custom(); ImageGenerationSettings.set(app, custom.id, "image-fixture-model")
        val saved = ImageGenerationSettings.selection(app)
        AssistantHelpSettings.setAskBeforeOnline(app, true)
        val owner = conversation()
        for (command in listOf("Generate with Lumo: a blue paper boat", "Use Lumo to create an image of a blue paper boat")) {
            assertTrue(owner.send(command)); val token = onlineApproval(owner)
            assertEquals(ChatProvider.LUMO, owner.onlineConsentPending)
            assertFalse(owner.onlineConsentImageTool!!.contains("image-fixture-model"))
            owner.approveOnlineOnce(true, token); finished(owner); assertNull(owner.error)
            assertEquals(saved, ImageGenerationSettings.selection(app))
        }
        assertEquals(2, calls.size); assertEquals(0, modelCalls)
        assertTrue(calls.all { it.provider == ChatProvider.LUMO && it.plan.forceLumo && it.sources.isEmpty() })
    }

    @Test fun editSendsExactlyTheCurrentPhotoWithoutMetadataFilesNamesOrHistoricalContext() = onMain {
        val earlier = photo("OTHER-PRIVATE.jpg", PhotoPrivacyFixtures.JPEG)
        val selected = photo().copy(text = "SECRET attachment text", document = LumoDocument.fromBytes("SECRET original file".toByteArray(), "image/jpeg"))
        val original = selected.images.single().jpeg; val owner = conversation()
        owner.restore(listOf(LumoMessage("user", "SECRET earlier chat", listOf(earlier)), LumoMessage("assistant", "Earlier answer")), "")
        assertTrue(owner.stageAttachment { selected }); assertTrue(owner.send(modification)); finished(owner)
        assertNull(owner.error); assertEquals(0, modelCalls)
        val call = calls.single(); assertEquals(ChatProvider.LUMO, call.provider)
        assertEquals(LumoPhotoEditing.Operation.EDIT, call.plan.operation); assertEquals("replace the background with white", call.plan.prompt)
        val prepared = call.sources.single()
        assertEquals("Selected image", prepared.name); assertNull(prepared.text); assertNull(prepared.document); assertNull(prepared.pdf)
        assertEquals(PhotoPrivacyFixtures.JPEG, prepared.images.single().jpeg)
        assertEquals(original, selected.images.single().jpeg); assertNotEquals(original, prepared.images.single().jpeg)
        assertSame(selected, owner.messages.last { it.role == "user" }.attachments.single())
        assertSame(earlier, owner.messages.first().attachments.single())
    }

    private suspend fun directEditUsesLumo(command: String) {
        val owner = conversation(); assertTrue(owner.stageAttachment { photo() })
        assertTrue(owner.send(command)); finished(owner)
        assertNull(owner.error); assertEquals(0, modelCalls)
        val call = calls.single(); assertEquals(ChatProvider.LUMO, call.provider)
        assertEquals(LumoPhotoEditing.Operation.EDIT, call.plan.operation); assertEquals(command, call.plan.prompt)
        assertEquals(PhotoPrivacyFixtures.JPEG, call.sources.single().images.single().jpeg)
        assertEquals(listOf(LumoPhotoEditing.NAME), owner.messages.last().tools)
    }
    @Test fun localAiCanRemoveTheBackgroundThroughTheNativeLumoEditRoute() = onMain {
        directEditUsesLumo("remove the background from this photo")
    }
    @Test fun localAiCanAddAHatThroughTheNativeLumoEditRoute() = onMain {
        directEditUsesLumo("add a red hat to this photo")
    }
    @Test fun localAiCanReplaceTheSkyThroughTheNativeLumoEditRoute() = onMain {
        directEditUsesLumo("replace the sky in this photo with a sunset")
    }
    @Test fun explanatoryEditWordingDoesNotSelectOrUploadAPhoto() = onMain {
        val owner = conversation(allowModel = true); assertTrue(owner.stageAttachment { photo() })
        assertTrue(owner.send("Edit this image is the command used in the tutorial")); finished(owner)
        assertNull(owner.error); assertTrue(calls.isEmpty()); assertEquals(1, modelCalls)
        assertNull(owner.onlineConsentToken); assertNull(owner.mediaConsentToken)
        assertEquals("Reference explanation fixture.", owner.messages.last().text)
    }

    @Test fun modifyPhotoBindsTheChosenVisibleImageAndPreservesDraftAndUnrelatedPendingFiles() = onMain {
        val selected = photo().copy(images = listOf(LumoImage("not-selected-invalid-image"), LumoImage(PhotoPrivacyFixtures.JPEG)))
        val unrelated = LumoAttachment("pending.txt", text = "Unsent private text")
        val owner = conversation(); owner.restore(listOf(LumoMessage("assistant", "Visible result", listOf(selected))), "Unsent composer draft")
        assertTrue(owner.stageAttachment { unrelated })
        assertFalse(owner.modifyPhoto(photo(), 0, "replace the sky")); assertTrue(calls.isEmpty())
        assertTrue(owner.modifyPhoto(selected, 1, "replace the sky")); finished(owner)
        assertNull(owner.error); assertEquals("replace the sky", calls.single().plan.prompt)
        assertEquals(PhotoPrivacyFixtures.JPEG, calls.single().sources.single().images.single().jpeg)
        assertEquals("Unsent composer draft", owner.draft); assertEquals(listOf(unrelated), owner.stagedAttachments.toList())
        assertSame(selected, owner.messages.first().attachments.single())
        assertEquals(2, selected.images.size)
        val copied = owner.messages.last { it.role == "user" }.attachments.single()
        assertNotSame(selected, copied); assertEquals(1, copied.images.size)
    }
    @Test fun visibleModifyActionRetainsMultilineInstructionsAndNeverFallsToOrdinaryLocalAi() = onMain {
        val selected = photo(); val owner = conversation()
        owner.restore(listOf(LumoMessage("assistant", "Visible image", listOf(selected))), "Unsent draft")
        val instructions = "Make sky blue\nRemove the cloud"
        assertTrue(owner.modifyPhoto(selected, 0, instructions)); finished(owner)
        assertNull(owner.error); assertEquals(0, modelCalls)
        val call = calls.single(); assertEquals(ChatProvider.LUMO, call.provider)
        assertEquals(LumoPhotoEditing.Operation.EDIT, call.plan.operation); assertEquals(instructions, call.plan.prompt)
        assertEquals(PhotoPrivacyFixtures.JPEG, call.sources.single().images.single().jpeg)
        assertEquals("Unsent draft", owner.draft); assertEquals(listOf(LumoPhotoEditing.NAME), owner.messages.last().tools)
    }

    @Test fun localOnlyRejectsGenerationAndEditsEvenForAnExplicitOnlineSend() = onMain {
        ChatRoutingSettings.setLocalOnly(app, true)
        for (command in listOf(generation, modification)) {
            val owner = conversation()
            if (command == modification) assertTrue(owner.stageAttachment { photo() })
            assertTrue(owner.send(command, explicitOnline = true)); finished(owner)
            assertNoOutput(owner); assertTrue(calls.isEmpty()); assertNotNull(owner.error)
            assertNull(owner.onlineConsentToken); assertNull(owner.mediaConsentToken)
        }
        assertTrue(ChatRoutingSettings.localOnly(app))
    }

    @Test fun ghostCannotEditOriginalPhotosOrOfferAnUploadApproval() = onMain {
        val owner = conversation(ghost = true); val selected = photo()
        assertTrue(owner.stageAttachment { selected }); assertTrue(owner.send(modification)); finished(owner)
        assertNoOutput(owner); assertTrue(calls.isEmpty()); assertNotNull(owner.error)
        assertNull(owner.onlineConsentToken); assertNull(owner.mediaConsentToken)
        assertEquals(selected.images.single().jpeg, owner.messages.single().attachments.single().images.single().jpeg)
    }

    @Test fun ghostGenerationDenialSendsNothingAndEveryLaterGenerationNeedsFreshApproval() = onMain {
        val owner = conversation(ghost = true)
        assertTrue(owner.send(generation)); var token = onlineApproval(owner)
        assertEquals(ChatProvider.LUMO, owner.onlineConsentPending)
        assertTrue(owner.onlineConsentImageTool!!.contains("new image prompt")); assertTrue(calls.isEmpty())
        owner.approveOnlineOnce(false, token); finished(owner); assertNoOutput(owner); assertTrue(calls.isEmpty())
        repeat(2) {
            assertTrue(owner.send(generation)); val next = onlineApproval(owner); assertNotEquals(token, next); token = next
            owner.approveOnlineOnce(true, next); finished(owner); assertNull(owner.error)
            assertNull(owner.mediaConsentToken)
        }
        assertEquals(2, calls.size); assertTrue(calls.all { it.sources.isEmpty() }); assertEquals(0, modelCalls)
        owner.close(); assertTrue(owner.messages.isEmpty())
    }

    @Test fun localDescriptionPrivacyChoiceBlocksImageEditingWithoutInferenceOrOriginalUpload() = onMain {
        OnlineMediaSettings.setMode(app, OnlineMediaMode.LOCAL_DESCRIPTION)
        val owner = conversation(); assertTrue(owner.stageAttachment { photo() })
        assertTrue(owner.send(modification)); finished(owner)
        assertNoOutput(owner); assertTrue(calls.isEmpty()); assertNotNull(owner.error)
        assertEquals(OnlineMediaMode.LOCAL_DESCRIPTION, OnlineMediaSettings.mode(app))
    }

    @Test fun editWaitsForBothOnlineApprovalAndTheExactPhotoConsentToken() = onMain {
        AssistantHelpSettings.setAskBeforeOnline(app, true); OnlineMediaSettings.setAskEveryTime(app, true)
        val owner = conversation(); assertTrue(owner.stageAttachment { photo() }); assertTrue(owner.send(modification))
        val online = onlineApproval(owner); assertTrue(calls.isEmpty()); assertNull(owner.mediaConsentToken)
        owner.approveOnlineOnce(true, online)
        val media = mediaApproval(owner); assertTrue(calls.isEmpty())
        owner.chooseOnlineMedia(OnlineMediaMode.ERASE_METADATA, media + 1); delay(10)
        assertEquals(media, owner.mediaConsentToken); assertTrue(calls.isEmpty())
        owner.chooseOnlineMedia(OnlineMediaMode.ERASE_METADATA, media); finished(owner)
        assertNull(owner.error); assertEquals(1, calls.size); assertEquals(0, modelCalls)
        assertNull(owner.mediaConsentToken); assertNull(owner.onlineConsentToken)
        assertTrue(AssistantHelpSettings.askBeforeOnline(app)); assertTrue(OnlineMediaSettings.askEveryTime(app))
    }

    @Test fun missingMultipleOrMalformedPhotosNeverReachTheImageBackend() = onMain {
        val missing = conversation(); assertTrue(missing.send(modification)); finished(missing)
        assertEquals(2, missing.messages.size); assertTrue(missing.messages.last().text.contains("one image"))
        val multiple = conversation(); assertTrue(multiple.stageAttachment { photo().copy(images = listOf(LumoImage(PhotoPrivacyFixtures.JPEG), LumoImage(PhotoPrivacyFixtures.JPEG))) })
        assertTrue(multiple.send(modification)); finished(multiple); assertEquals(2, multiple.messages.size)
        val malformed = conversation(); assertTrue(malformed.stageAttachment { photo(encoded = "not-a-valid-photo") })
        assertTrue(malformed.send(modification)); finished(malformed); assertNoOutput(malformed); assertNotNull(malformed.error)
        assertTrue(calls.isEmpty()); assertEquals(0, modelCalls)
    }

    @Test fun selectedReferencesAndRegeneratedMessagesDoNotReplayImageTools() = onMain {
        val selected = conversation(selection = generation, reference = true, allowModel = true)
        assertTrue(selected.send(generation)); finished(selected)
        assertTrue(selected.messages.first().selectedTextReference); assertTrue(calls.isEmpty()); assertEquals(1, modelCalls)
        val owner = conversation(allowModel = true)
        val original = LumoMessage("user", "Explain a paper boat")
        owner.restore(listOf(original, LumoMessage("assistant", "Previous explanation")), "")
        assertTrue(owner.beginMessageEdit(original.id)); assertTrue(owner.resendEditedMessage(generation)); finished(owner)
        assertTrue(owner.messages.first().responseRegeneration); assertTrue(calls.isEmpty())
        assertEquals(2, modelCalls); assertEquals("Reference explanation fixture.", owner.messages.last().text)
    }

    @Test fun stopPreventsAnUncancellableLateImageResultFromPublishing() = onMain {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val owner = conversation(tool = { _, _, _, _ -> entered.complete(Unit); withContext(NonCancellable) { release.await() }; output() })
        assertTrue(owner.send(generation)); entered.await(); owner.stop(); release.complete(Unit); delay(100)
        assertNoOutput(owner); assertFalse(owner.busy); assertEquals(1, calls.size)
        assertNull(owner.onlineConsentToken); assertNull(owner.mediaConsentToken)
    }

    @Test fun changedGenerationSettingsRevokeAResultBeforePublication() = onMain {
        val custom = custom(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val owner = conversation(tool = { _, _, _, _ -> entered.complete(Unit); withContext(NonCancellable) { release.await() }; output() })
        assertTrue(owner.send(generation)); entered.await()
        ImageGenerationSettings.set(app, custom.id, "image-fixture-model")
        release.complete(Unit); finished(owner)
        assertNoOutput(owner); assertEquals(1, calls.size)
    }

    @Test fun removedCustomImageProviderCannotPublishItsLateResult() = onMain {
        val custom = custom(); ImageGenerationSettings.set(app, custom.id, "image-fixture-model")
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val owner = conversation(tool = { _, provider, _, _ -> assertEquals(custom.provider, provider); entered.complete(Unit); withContext(NonCancellable) { release.await() }; output() })
        assertTrue(owner.send(generation)); entered.await(); ProviderRegistry.remove(app, custom.id); release.complete(Unit); finished(owner)
        assertNoOutput(owner); assertEquals(1, calls.size)
    }
}
