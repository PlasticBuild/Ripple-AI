package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Prompt text only: routing, parsing, review and execution are deliberately untouched. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class BraveWebsitePlainAnswerPolicyTest {
    @Test fun answerAlwaysCarriesPlainAnswerPolicyEvenWithASavedPromptAndOtherPurposesDoNot() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("circle_custom", 0).edit().clear().commit()
        val tools = setOf(BraveToolName.PDF, BraveToolName.TEXT)
        val schema = "return ONLY {\"ripple_tool\":{\"name\":\"one enabled name\",\"arguments\":{\"request\":\"one exact operation for the user to review\"}}}."
        // A saved editable prompt (even one that invites proposals) is used verbatim and cannot remove the policy.
        val saved = "Always look for a utility that could help and propose it."
        assertTrue(BraveWebsitePromptSettings.set(app, saved))
        assertEquals(saved, BraveWebsitePromptSettings.get(app))
        val answer = BraveWebsiteContract.prompt("Summarize the shelf plan.", emptyList(), false, false,
            BraveWebsitePurpose.ANSWER, BraveWebsitePromptSettings.get(app), tools, BraveWebsiteToolCatalog.VALIDATION)
        assertTrue(answer.startsWith(saved + "\n\n"))
        assertTrue(answer.contains("Enabled local tool names: pdf, text."))
        assertTrue(answer.contains(schema))
        assertTrue(answer.contains(BraveWebsiteContract.PLAIN_ANSWER_POLICY))
        assertTrue(BraveWebsiteContract.PLAIN_ANSWER_POLICY.contains("requested format without tool JSON"))
        val jsonRequest = "Summarize the shelf plan as JSON data without creating a file."
        val jsonAnswer = BraveWebsiteContract.prompt(jsonRequest, emptyList(), false, false, BraveWebsitePurpose.ANSWER, saved, tools)
        assertTrue(jsonAnswer.endsWith("Current user request:\n" + jsonRequest))
        assertTrue(answer.indexOf(schema) < answer.indexOf(BraveWebsiteContract.PLAIN_ANSWER_POLICY))
        assertTrue(answer.endsWith("Current user request:\nSummarize the shelf plan."))
        // Non-answer website purposes never receive tool or proposal guidance.
        for (purpose in listOf(BraveWebsitePurpose.RESEARCH, BraveWebsitePurpose.TRANSLATION, BraveWebsitePurpose.TASKING,
            BraveWebsitePurpose.SCREEN_TEXT, BraveWebsitePurpose.CAPTURE_IMAGE, BraveWebsitePurpose.CHAT_PHOTO)) {
            val other = BraveWebsiteContract.prompt("Synthetic request", emptyList(), false, false, purpose, saved, emptySet())
            assertFalse(purpose.name, other.contains(BraveWebsiteContract.PLAIN_ANSWER_POLICY))
            assertFalse(purpose.name, other.contains("ripple_tool"))
        }
        // The aligned default no longer invites proposals merely because a utility could help.
        BraveWebsitePromptSettings.reset(app)
        val default = BraveWebsitePromptSettings.get(app)
        assertEquals(BraveWebsitePromptSettings.DEFAULT, default)
        assertFalse(default.contains("can help, propose"))
        assertTrue(default.contains("explicitly asks"))
        assertTrue(default.contains("Never add tool JSON after ordinary prose"))
        assertTrue(default.contains("human review"))
        assertTrue(BraveWebsitePromptSettings.valid(default))
        // Proposal parsing is unchanged: standalone schema parses, prose-plus-JSON never does.
        val standalone = "{\"ripple_tool\":{\"name\":\"text\",\"arguments\":{\"request\":\"uppercase this\"}}}"
        assertEquals(BraveToolRequest(BraveToolName.TEXT, "uppercase this"), BraveWebsiteToolRequests.parse(standalone))
        assertNull(BraveWebsiteToolRequests.parse("Total hooks: 24.\n\n$standalone"))
    }
}
