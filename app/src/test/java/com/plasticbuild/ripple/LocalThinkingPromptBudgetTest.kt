package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real app prompt builders must not accidentally leave the in-chat Thinking switch at 256. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LocalThinkingPromptBudgetTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun reset() {
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        ForegroundReplyFixture.pin(app)
    }

    @Test fun mainAndSummonedAssistantDefaultPromptsGetTheVisibleThinkingBudget() {
        val question = "Compare rainbows and sundogs, then give three examples of each."
        val history = listOf(LumoMessage("user", question))
        LocalReplyLimitPreferences.setThinking(app, true)
        val policy = LocalReplyLimitPreferences.capture(app)
        for (assistant in listOf(false, true)) {
            val prompt = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, assistant,
                latestQuestion = question)
            val reminder = ChatProviders.localTurnReminder(app, ChatProvider.LOCAL, history, true)
            assertEquals(1024, LocalReplyTokenBudget.forRequest(policy, false, prompt + "\n" + reminder))
            assertEquals(256, LocalReplyTokenBudget.forRequest(policy, true, prompt + "\n" + reminder))
        }
    }

    @Test fun customToolHintsDoNotReduceAnAdmittedThinkingReplyOrMutateItsNextTurnChoice() {
        assertTrue(AssistantPromptSettings.save(app, AssistantPromptContext.CHAT, ChatProvider.LOCAL,
            "Explain carefully; when needed use ripple_tool. Keep required tool records complete."))
        LocalReplyLimitPreferences.setThinking(app, true)
        val admitted = LocalReplyLimitPreferences.capture(app)
        LocalReplyLimitPreferences.setThinking(app, false)
        val prompt = AssistantPromptSettings.conversation(app, ChatProvider.LOCAL, true, false,
            latestQuestion = "Compare rainbows and sundogs.")
        assertTrue(prompt.contains("ripple_tool"))
        assertEquals(1024, LocalReplyTokenBudget.forRequest(admitted, false, prompt))
        assertEquals(256, LocalReplyTokenBudget.forRequest(LocalReplyLimitPreferences.capture(app), false, prompt))
    }
}
