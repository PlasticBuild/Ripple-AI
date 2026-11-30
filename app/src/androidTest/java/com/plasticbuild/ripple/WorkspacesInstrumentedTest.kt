package com.plasticbuild.ripple

import android.app.ActivityManager
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.plasticbuild.ripple.MainActivity
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Actual Settings/Home controls, real scoped disk data and original attachment text.
 * Explicit synthetic opt-in only. No question is submitted, model loaded or HTTP request made.
 */
@RunWith(AndroidJUnit4::class)
class WorkspacesInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val name = TestName()
    @get:Rule val timeout = Timeout(180, TimeUnit.SECONDS)
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private var scenario: ActivityScenario<MainActivity>? = null
    private val created = mutableListOf<WorkspaceId>()
    private val beforePreferences = linkedMapOf<String, Any?>()
    private var prepared = false
    private val prefix = "ripple128-workspace-${UUID.randomUUID()}"
    private val report = JSONObject().put("passed", false).put("scope", "Actual MainActivity Settings/Home workspace controls; synthetic messages, memory and document attachments; no submitted provider/native/network turn")
    private var defaultMemory: ByteArray? = null

    @Before fun openActualHome() {
        assumeTrue("Workspaces UI runs only on the prepared synthetic device",
            InstrumentationRegistry.getArguments().getString("workspaces") == "synthetic")
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        assertTrue("Prepare synthetic accessibility", SettingsSession.accessibilityEnabled(app))
        assertTrue("Complete synthetic setup", FirstRunSetupPreferences.completed(app))
        assertFalse("Begin this isolated fixture with Workspaces off", WorkspaceStore.enabled(app))
        val preferences = app.getSharedPreferences("circle_custom", 0)
        listOf(WorkspaceStore.ENABLED_KEY, "workspace_selected_id", "main_chat_id", "home_attachment_id", "home_attachment_provider", "home_attachment_at", InterfaceAnimations.KEY)
            .forEach { beforePreferences[it] = preferences.all[it] }
        defaultMemory = File(app.noBackupFilesDir, "user-memory.json").takeIf { it.exists() }?.readBytes()
        assertTrue(preferences.edit().putBoolean(InterfaceAnimations.KEY, false).commit())
        prepared = true
        runBlocking { WorkspaceStore.refresh(app) }
        scenario = ActivityScenario.launch(MainActivity.homeIntent(app).setAction(Intent.ACTION_MAIN))
        automation.adoptShellPermissionIdentity(android.Manifest.permission.REORDER_TASKS)
        try {
            scenario!!.onActivity {
                it.getSystemService(ActivityManager::class.java).moveTaskToFront(it.taskId, 0)
                it.window.decorView.requestFocus()
            }
        } finally { automation.dropShellPermissionIdentity() }
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription("Settings").fetchSemanticsNodes().isNotEmpty() }
        ready()
    }
    private fun ready() = runBlocking { withTimeout(15_000) { while (LumoSupport.homeLoading || LumoSupport.workspaceChanging) delay(25) } }
    private fun makeSpace(label: String): WorkspaceId = runBlocking { WorkspaceStore.create(app, label).also { created += it } }
    private fun switch(owner: WorkspaceId) {
        runBlocking { LumoSupport.changeWorkspace(app, WorkspaceSelection(true, owner)) }; ready(); compose.waitForIdle()
    }
    private fun pick(label: String) {
        compose.onNodeWithTag("workspace-picker").assertIsDisplayed().performClick()
        compose.onNodeWithText(label).performClick()
        ready(); compose.waitForIdle()
    }
    private fun capture(suffix: String) {
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try { File(app.getExternalFilesDir(null), "$prefix-$suffix.png").outputStream().use {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        } } finally { bitmap.recycle() }
    }

    @After fun restoreAndSaveEvidence() {
        if (!prepared) return
        try {
            scenario?.close(); scenario = null
            instrumentation.runOnMainSync { LumoSupport.clearHome() }
            runBlocking {
                WorkspaceStore.commitSelection(app, WorkspaceSelection(false))
                WorkspaceStore.refresh(app)
                created.forEach { WorkspaceStore.delete(app, it) }
            }
            val prefs = app.getSharedPreferences("circle_custom", 0)
            val edit = prefs.edit()
            beforePreferences.forEach { (key, value) -> when (value) {
                null -> edit.remove(key)
                is Boolean -> edit.putBoolean(key, value)
                is String -> edit.putString(key, value)
                is Long -> edit.putLong(key, value)
                else -> error("Unexpected synthetic preference type: $key")
            } }
            assertTrue(edit.commit())
            runBlocking { WorkspaceStore.refresh(app) }
            val after = File(app.noBackupFilesDir, "user-memory.json").takeIf { it.exists() }?.readBytes()
            if (defaultMemory == null) assertNull("Default memory was not created", after) else assertArrayEquals(defaultMemory, after)
            beforePreferences.forEach { (key, value) -> assertEquals("Restore $key", value, prefs.all[key]) }
            report.put("restored", true).put("defaultMemoryBytesUnchanged", true)
        } catch (failure: Throwable) {
            report.put("passed", false).put("restored", false).put("cleanupError", failure.javaClass.simpleName)
            throw failure
        } finally {
            report.put("selector", name.methodName).put("createdWorkspaceCount", created.size)
            File(app.getExternalFilesDir(null), "$prefix.json").writeText(report.toString(2))
        }
    }

    @Test fun actualSettingsCreateRenameDeleteAndPickerPreserveDefaultMemory() {
        compose.onNodeWithTag("workspace-picker").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Memory, history & storage").performScrollTo().performClick()
        compose.onNodeWithTag("workspaces-enabled").performScrollTo().assertIsOff().performClick()
        ready()
        compose.onNodeWithTag("workspaces-enabled").assertIsOn()
        compose.onNodeWithText("Manage workspaces").performScrollTo().performClick()
        compose.onNodeWithText("Create workspace").performClick()
        val title = "UI ${UUID.randomUUID().toString().take(6)}"
        compose.onNodeWithTag("workspace-name").performTextInput(title)
        compose.onNodeWithText("Create", substring = false).performClick()
        compose.waitUntil(15_000) { WorkspaceStore.state.value.title == title }
        val owner = WorkspaceStore.id(app); created += owner
        compose.onNodeWithText("Manage workspaces").performScrollTo().performClick()
        compose.onNodeWithText("Rename $title").performClick()
        val renamed = "$title renamed"
        compose.onNodeWithTag("workspace-name").performTextReplacement(renamed)
        compose.onNodeWithText("Save name").performClick()
        compose.waitUntil(10_000) { WorkspaceStore.state.value.title == renamed }
        capture("renamed")
        compose.onNodeWithText("Delete $renamed").performClick()
        compose.onNodeWithText("Delete workspace", substring = false).performClick()
        compose.waitUntil(15_000) { WorkspaceStore.state.value.records.none { it.id == owner } }
        assertEquals(WorkspaceId.DEFAULT, WorkspaceStore.id(app))
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag("workspace-picker").assertIsDisplayed().assertTextEquals("Workspace: Default")
        capture("default")
        report.put("passed", true).put("renameKeptIdentity", owner.value).put("deletedNamedContainer", !File(app.noBackupFilesDir, "workspaces/${owner.value}").exists())
    }

    @Test fun actualHomePickerKeepsSameIdHistoryMemoryAndAttachmentContentSeparate() {
        val aLabel = "Alpha fixture"; val bLabel = "Bravo fixture"
        val a = makeSpace(aLabel); val b = makeSpace(bLabel); val id = UUID.randomUUID().toString(); val now = System.currentTimeMillis()
        runBlocking {
            for ((owner, marker) in listOf(a to "ALPHA", b to "BRAVO")) {
                val content = WorkspaceStore.bound(app, owner)
                ChatHistoryStore.save(content, StoredLumoChat(id, "$marker workspace chat", now, now,
                    listOf(LumoMessage("user", "$marker visible message", listOf(LumoAttachment("$marker document", text = "$marker ORIGINAL DOCUMENT"))),
                        LumoMessage("assistant", "$marker visible answer")), provider = "local", workspaceId = owner))
                UserMemoryStore.save(content, "$marker PRIVATE MEMORY")
            }
        }
        switch(a)
        instrumentation.runOnMainSync { LumoSupport.openHomeChat(app, id) }; ready()
        compose.onNodeWithText("ALPHA visible answer").assertIsDisplayed()
        compose.onNodeWithText("BRAVO visible answer").assertDoesNotExist()
        capture("alpha")
        pick(bLabel)
        instrumentation.runOnMainSync { LumoSupport.openHomeChat(app, id) }; ready()
        compose.onNodeWithText("BRAVO visible answer").assertIsDisplayed()
        compose.onNodeWithText("ALPHA visible answer").assertDoesNotExist()
        val current = requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
        assertEquals(b, current.workspaceId)
        assertEquals("BRAVO ORIGINAL DOCUMENT", current.messages.first().attachments.single().text)
        runBlocking {
            assertTrue(UserMemoryStore.prompt(WorkspaceStore.bound(app, b), "memory", 2200).contains("BRAVO"))
            assertFalse(UserMemoryStore.prompt(WorkspaceStore.bound(app, b), "memory", 2200).contains("ALPHA"))
        }
        capture("bravo")
        pick(aLabel)
        compose.onNodeWithText("ALPHA visible answer").assertIsDisplayed()
        compose.onNodeWithText("BRAVO visible answer").assertDoesNotExist()
        assertEquals("ALPHA ORIGINAL DOCUMENT", LumoSupport.conversation(LumoSupport.homeUrl(app))?.messages?.first()?.attachments?.single()?.text)
        report.put("passed", true).put("sameChatIdentifierIsolated", true).put("originalAttachmentTextPreserved", true)
    }

    @Test fun actualPickerRejectsStagedAttachmentThenSwitchesWithoutCarryingIt() {
        val a = makeSpace("Pending Alpha"); val b = makeSpace("Empty Bravo")
        switch(a)
        val url = LumoSupport.homeUrl(app); val original = requireNotNull(LumoSupport.conversation(url))
        val attachment = LumoAttachment("Unsent document", text = "UNSENT ALPHA ONLY")
        instrumentation.runOnMainSync { original.draft = "ALPHA unsent draft"; original.stagedAttachments += attachment }
        pick("Empty Bravo")
        compose.onNodeWithText("Send or remove pending attachments before switching workspaces.").assertIsDisplayed()
        assertEquals(a, WorkspaceStore.id(app)); assertSame(original, LumoSupport.conversation(url))
        assertSame(attachment, original.stagedAttachments.single())
        capture("blocked")
        compose.onNodeWithText("OK").performClick()
        instrumentation.runOnMainSync { original.stagedAttachments.clear(); attachment.discard() }
        pick("Empty Bravo")
        assertEquals(b, WorkspaceStore.id(app))
        val next = requireNotNull(LumoSupport.conversation(LumoSupport.homeUrl(app)))
        assertTrue(next.messages.isEmpty()); assertTrue(next.stagedAttachments.isEmpty()); assertEquals("", next.draft)
        capture("empty")
        pick("Pending Alpha")
        assertEquals("ALPHA unsent draft", LumoSupport.conversation(LumoSupport.homeUrl(app))?.draft)
        report.put("passed", true).put("stagedAttachmentPreservedWhenRejected", true).put("noAttachmentOrDraftTransferred", true)
    }
}
