package com.plasticbuild.ripple

import android.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Uses the actual request policy, delegation state machine and outbound adapter.
 * Only the final provider answer is synthetic; no HTTP or native model runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class OnlineMediaDispatchTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val photo = Base64.encodeToString(PhotoPrivacyFixtures.privateComment(), Base64.NO_WRAP)
    private val history get() = listOf(LumoMessage("user", "Describe the colors", listOf(LumoAttachment("photo.jpg", listOf(LumoImage(photo))))))

    @Before fun resetSyntheticPolicy() { app.getSharedPreferences("circle_custom", 0).edit().clear().commit() }

    @Test fun explicitEraseBypassesImplicitDescriptionHelperAndDispatchesOneOnlineAnswer(): Unit = runBlocking {
        OnlineMediaSettings.setMode(app, OnlineMediaMode.LOCAL_DESCRIPTION)
        OnlineMediaSettings.setAskEveryTime(app, true)
        AssistantHelpSettings.setLocalEnabled(app, false)
        val source = history
        val request = OnlineMediaRequest(app, OnlineMediaMode.ERASE_METADATA)
        val policy = OnlineMediaProcessing.helpPolicy(app, primaryIsLocal = false, mode = request.resolve(source), history = source)
        assertFalse("One-time Erase cannot inherit an implicit local helper from the saved default", policy.allowLocalHelper)
        assertFalse("Ordinary online Erase must work without an installed local model", policy.requiresLocalRuntime)
        val phases = mutableListOf<AssistantHelpPhase>()
        val answer = AssistantDelegation.complete(ChatProvider.LUMO, source, "Answer.", false, false,
            policy.allowLocalHelper, false, ChatProvider.LUMO, AssistantHelpBackend { invocation, _ ->
                phases += invocation.phase
                assertEquals(ChatProvider.LUMO, invocation.provider)
                val prepared = request.prepare(invocation.history, invocation.systemPrompt)
                val wire = LumoProtocol.payload(prepared.history, systemPrompt = prepared.systemPrompt, visualSearchPrompt = false)
                val image = wire.getJSONArray("messages").getJSONObject(1).getJSONArray("content").getJSONObject(1)
                    .getJSONObject("image_url").getString("url").substringAfter(";base64,")
                assertEquals(PhotoPrivacyFixtures.JPEG, image)
                assertEquals(photo, source.single().attachments.single().images.single().jpeg)
                "A synthetic provider answer."
            }, update = {})
        assertEquals("A synthetic provider answer.", answer)
        assertEquals(listOf(AssistantHelpPhase.ANSWER), phases)
        assertEquals(OnlineMediaMode.LOCAL_DESCRIPTION, OnlineMediaSettings.mode(app))
    }

    @Test fun anExplicitLocalHelperToggleStillPermitsDelegationWithEraseSelected(): Unit = runBlocking {
        OnlineMediaSettings.setMode(app, OnlineMediaMode.LOCAL_DESCRIPTION)
        AssistantHelpSettings.setLocalEnabled(app, true)
        val policy = OnlineMediaProcessing.helpPolicy(app, primaryIsLocal = false, mode = OnlineMediaMode.ERASE_METADATA, history = history)
        assertTrue(policy.allowLocalHelper)
        assertTrue(policy.requiresLocalRuntime)
        val phases = mutableListOf<AssistantHelpPhase>()
        AssistantDelegation.complete(ChatProvider.LUMO, history, "Answer.", false, false,
            policy.allowLocalHelper, false, ChatProvider.LUMO, AssistantHelpBackend { invocation, _ ->
                phases += invocation.phase
                "A direct answer needing no helper."
            }, update = {})
        assertEquals(listOf(AssistantHelpPhase.DECISION), phases)
    }

    @Test fun selectedDescriptionAndNativePrimaryRetainTheirRequiredLocalOwnership() {
        OnlineMediaSettings.setMode(app, OnlineMediaMode.ERASE_METADATA)
        val description = OnlineMediaProcessing.helpPolicy(app, primaryIsLocal = false, mode = OnlineMediaMode.LOCAL_DESCRIPTION, history = history)
        assertTrue(description.allowLocalHelper); assertTrue(description.requiresLocalRuntime)
        val native = OnlineMediaProcessing.helpPolicy(app, primaryIsLocal = true, mode = OnlineMediaMode.ERASE_METADATA, history = history)
        assertTrue("A native primary always owns its local request", native.requiresLocalRuntime)
    }
}
