package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class ChatContentRevisionTest {
    private fun record() = StoredLumoChat("stored-id", "Generated title", 500L, 1000L,
        listOf(LumoMessage("user", "Original text", listOf(LumoAttachment("Photo", listOf(LumoImage("jpeg-one")), "Document text")), id = "message-id")),
        draft = "Draft")
    private fun ChatContentRevision.version(chat: StoredLumoChat, now: Long = 9000L) =
        version(chat.messages, chat.draft, chat.provider, chat.origin, now)

    @Test fun repeatedRefreshKeepsOldTimestampAndDoesNotRequestAnotherWrite() {
        val chat = record()
        val revision = ChatContentRevision(0L).apply { restore(chat, durable = true) }
        repeat(5) {
            assertEquals(1000L, revision.version(chat, 9000L + it))
            assertFalse(revision.needsSave(1000L))
        }
    }

    @Test fun presentationTitleChangesAreNotConversationEdits() {
        val chat = record()
        val revision = ChatContentRevision(0L).apply { restore(chat, durable = true) }
        assertEquals(chat.updatedAt, revision.version(chat.copy(title = "Better generated title")))
    }

    @Test fun actualDraftMessageDocumentAndPhotoChangesEachAdvanceTimestamp() {
        val original = record()
        val variants = listOf(
            original.copy(draft = "Edited draft"),
            original.copy(messages = original.messages + LumoMessage("assistant", "New reply")),
            original.copy(messages = listOf(original.messages.single().copy(text = "Corrected text"))),
            original.copy(messages = listOf(original.messages.single().copy(displayText = "Visible correction"))),
            original.copy(messages = listOf(original.messages.single().copy(attachments = listOf(LumoAttachment("Photo", listOf(LumoImage("jpeg-two")), "Document text"))))),
            original.copy(messages = listOf(original.messages.single().copy(attachments = listOf(LumoAttachment("Photo", listOf(LumoImage("jpeg-one")), "Edited document"))))),
            original.copy(provider = "local"), original.copy(origin = ChatOrigin.ASSISTANT),
            original.copy(messages = listOf(original.messages.single().copy(request = ChatRequestState()))),
            original.copy(messages = listOf(original.messages.single().copy(tools = listOf("Maps")))),
        )
        variants.forEach { changed ->
            val revision = ChatContentRevision(0L).apply { restore(original, durable = true) }
            assertEquals(9000L, revision.version(changed))
            assertTrue(revision.needsSave(9000L))
            revision.committed(9000L)
            assertEquals(9000L, revision.version(changed, 12000L))
            assertFalse(revision.needsSave(9000L))
        }
    }

    @Test fun failedOrCancelledWriteRemainsRetryableWithoutChangingItsTimestamp() {
        val chat = record()
        val revision = ChatContentRevision(0L).apply { restore(chat, durable = false) }
        repeat(3) {
            assertEquals(chat.updatedAt, revision.version(chat))
            assertTrue(revision.needsSave(chat.updatedAt))
        }
        revision.committed(chat.updatedAt)
        assertFalse(revision.needsSave(chat.updatedAt))
    }

    @Test fun olderSaveCompletionCannotAcknowledgeANewerEdit() {
        val chat = record()
        val revision = ChatContentRevision(0L).apply { restore(chat, durable = true) }
        val first = revision.version(chat.copy(draft = "First"), 2000L)
        val second = revision.version(chat.copy(draft = "Second"), 3000L)
        revision.committed(first)
        assertTrue(revision.needsSave(second))
        revision.committed(second)
        revision.committed(first)
        assertFalse(revision.needsSave(second))
    }

    @Test fun clockRollbackStillOrdersActualEditsButNotRefreshes() {
        val chat = record()
        val revision = ChatContentRevision(0L).apply { restore(chat, durable = true) }
        val changed = chat.copy(draft = "Edited")
        assertEquals(1001L, revision.version(changed, 100L))
        assertEquals(1001L, revision.version(changed, 200L))
    }

    private fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name).let {
        it.isAccessible = true; it.get(owner)
    }
    private fun content(revision: ChatContentRevision): Any = checkNotNull(field(revision, "content"))
    private fun rows(revision: ChatContentRevision): List<*> = field(content(revision), "messages") as List<*>

    @Test fun equalFreshWrappersAndDraftOnlyEditsReusePersistedRows() {
        val chat = record()
        val revision = ChatContentRevision(0).apply { restore(chat, true) }
        val before = content(revision)
        val originalRows = rows(revision)
        val recreated = chat.copy(messages = chat.messages.map { message -> message.copy(attachments = message.attachments.map {
            it.copy(images = it.images.map { image -> LumoImage(image.jpeg) })
        }) })
        repeat(5) {
            assertEquals(chat.updatedAt, revision.version(recreated))
            assertSame(before, content(revision))
            assertSame(originalRows, rows(revision))
        }
        assertEquals(9000, revision.version(recreated.copy(draft = "New draft")))
        assertNotSame(before, content(revision))
        assertSame(originalRows, rows(revision))
    }

    @Test fun streamingChangeReplacesOnlyChangedRowAndKeepsItsUnchangedAttachmentValues() {
        val initial = record()
        val chat = initial.copy(messages = listOf(initial.messages.single(),
            initial.messages.single().copy(role = "assistant", text = "Partial", id = "reply-id"),
            LumoMessage("user", "Third", id = "third-id", createdAt = 100)))
        val revision = ChatContentRevision(0).apply { restore(chat, true) }
        val before = rows(revision)
        val oldAttachments = field(checkNotNull(before[1]), "attachments")
        val changed = chat.copy(messages = chat.messages.toMutableList().also { it[1] = it[1].copy(text = "Partial answer") })
        assertEquals(9000, revision.version(changed))
        val after = rows(revision)
        assertSame(before[0], after[0]); assertSame(before[2], after[2])
        assertNotSame(before[1], after[1])
        assertSame(oldAttachments, field(checkNotNull(after[1]), "attachments"))
        assertEquals("Partial", field(checkNotNull(before[1]), "text"))
    }

    @Test fun mutableAttachmentsAndImagesCannotSilentlyChangeTheRememberedSnapshot() {
        val images = mutableListOf(LumoImage("jpeg-one"))
        val attachments = mutableListOf(LumoAttachment("Photo", images))
        val messages = mutableListOf(LumoMessage("user", "Text", attachments, id = "same-message", createdAt = 100))
        val chat = record().copy(messages = messages)
        val revision = ChatContentRevision(0).apply { restore(chat, true) }
        images[0] = LumoImage("jpeg-two")
        assertEquals(2000, revision.version(chat, 2000))
        attachments[0] = attachments[0].copy(name = "Renamed")
        assertEquals(3000, revision.version(chat, 3000))
        attachments.clear()
        assertEquals(4000, revision.version(chat, 4000))
        assertEquals(4000, revision.version(chat, 5000))
        messages.clear()
        assertEquals(6000, revision.version(chat, 6000))
        assertTrue(rows(revision).isEmpty())
    }

    @Test fun mutableToolsRequestEventsTasksAndQueuedPartsDoNotAliasStoredRows() {
        val tools = mutableListOf("Maps")
        val events = mutableListOf(ToolEvent("Maps", ToolPhase.STARTED))
        val task = LocalTask(original = LocalTaskSpan("id", 0, 4, 100, "UTC"), kind = LocalTaskKind.EXISTING_CHAT)
        val tasks = mutableListOf(task)
        val parts = mutableListOf(QueuedChatMessage("part", "Text", 100))
        val message = LumoMessage("user", "Text", tools = tools, request = ChatRequestState(events = events),
            taskPlan = LocalTaskPlan(workspaceId = "default", chatId = "chat", requestMessageId = "id", tasks = tasks),
            queuedParts = parts, createdAt = 100)
        val chat = record().copy(messages = listOf(message))
        val revision = ChatContentRevision(0).apply { restore(chat, true) }
        tools += "Search"
        assertEquals(2000, revision.version(chat, 2000))
        events[0] = events[0].copy(phase = ToolPhase.SUCCEEDED)
        assertEquals(3000, revision.version(chat, 3000))
        tasks[0] = task.copy(status = LocalTaskStatus.DONE)
        assertEquals(4000, revision.version(chat, 4000))
        parts[0] = parts[0].copy(createdAt = 101)
        assertEquals(5000, revision.version(chat, 5000))
        assertEquals(5000, revision.version(chat, 6000))
    }

    @Test fun replySourceTimestampAndQueueMetadataAloneRequirePersistence() {
        val assistant = LumoMessage("assistant", "Original answer", id = "00000000-0000-0000-0000-000000000001", createdAt = 1000)
        val attribution = ReplySource("local", "Local AI")
        assertTrue(attribution.valid())
        val parts = listOf(QueuedChatMessage("00000000-0000-0000-0000-000000000002", "First request", 100),
            QueuedChatMessage("00000000-0000-0000-0000-000000000003", "Second request", 200))
        val queued = LumoMessage("user", checkNotNull(ChatQueue.joined(parts)), id = parts.last().id,
            queuedParts = parts, createdAt = 200)
        val queuedMetadataChange = queued.copy(queuedParts = listOf(parts[0].copy(createdAt = 101), parts[1]))
        assertTrue(ChatQueue.valid(queued)); assertTrue(ChatQueue.valid(queuedMetadataChange))
        val variants = listOf(assistant to assistant.copy(replySource = attribution),
            assistant to assistant.copy(createdAt = 1001), queued to queuedMetadataChange)
        for ((baseline, changed) in variants) {
            val original = record().copy(messages = listOf(baseline))
            val revision = ChatContentRevision(0).apply { restore(original, true) }
            assertEquals(9000, revision.version(original.copy(messages = listOf(changed))))
            assertTrue(revision.needsSave(9000))
            revision.committed(9000)
            assertEquals(9000, revision.version(original.copy(messages = listOf(changed)), 10000))
            assertFalse(revision.needsSave(9000))
        }
    }

    @Test fun listGrowthReorderingAndTruncationAreNotMistakenForAnUnchangedPrefix() {
        val first = record().messages.single()
        val second = first.copy(id = "second", text = "Second")
        val third = first.copy(id = "third", text = "Third")
        val chat = record().copy(messages = listOf(first, second))
        val revision = ChatContentRevision(0).apply { restore(chat, true) }
        val originalRows = rows(revision)
        assertEquals(2000, revision.version(chat.copy(messages = listOf(first, second, third)), 2000))
        assertSame(originalRows[0], rows(revision)[0]); assertSame(originalRows[1], rows(revision)[1])
        assertEquals(3000, revision.version(chat.copy(messages = listOf(second, first, third)), 3000))
        assertEquals(listOf("second", first.id, "third"), rows(revision).map { field(checkNotNull(it), "id") })
        val beforeTruncate = rows(revision)
        assertEquals(4000, revision.version(chat.copy(messages = listOf(second)), 4000))
        assertEquals(1, rows(revision).size)
        assertSame(beforeTruncate[0], rows(revision)[0])
    }
}
