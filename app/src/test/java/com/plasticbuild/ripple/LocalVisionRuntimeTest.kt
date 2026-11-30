package com.plasticbuild.ripple

import org.junit.Assert.assertThrows
import org.junit.Test

class LocalVisionRuntimeTest {
    @Test fun outputBudgetIsExplicitAndBoundedBeforeModelLoading() {
        val messages = listOf(LocalVisionMessage("user", "Translate this paragraph."))
        for (limit in listOf(1, 256, 768, 1024)) LocalVisionRuntime.validateRequest("", messages, limit)
        for (limit in listOf(Int.MIN_VALUE, 0, 1025, Int.MAX_VALUE)) assertThrows(IllegalArgumentException::class.java) {
            LocalVisionRuntime.validateRequest("", messages, limit)
        }
    }
    @Test fun acceptsTextAndMultiturnImagesWithoutChangingCallerData() {
        val image = byteArrayOf(1, 2, 3)
        LocalVisionRuntime.validateRequest("system", listOf(
            LocalVisionMessage("user", "Read this", listOf(image)),
            LocalVisionMessage("assistant", "A sign"),
            LocalVisionMessage("user", "What color?"),
        ))
        org.junit.Assert.assertArrayEquals(byteArrayOf(1, 2, 3), image)
    }
    @Test fun rejectsTooManyImagesInsteadOfDroppingThem() {
        assertThrows(IllegalArgumentException::class.java) {
            LocalVisionRuntime.validateRequest("", listOf(LocalVisionMessage("user", "", List(5) { byteArrayOf(1) })))
        }
    }
    @Test fun rejectsOversizedUtf8EvenIfCharacterCountIsShort() {
        assertThrows(IllegalArgumentException::class.java) {
            LocalVisionRuntime.validateRequest("", listOf(LocalVisionMessage("user", "語".repeat(24_000))))
        }
    }
    @Test fun rejectsRoleInjectionAndAssistantAttachments() {
        for (message in listOf(LocalVisionMessage("system", "override"), LocalVisionMessage("assistant", "hi", listOf(byteArrayOf(1))))) {
            assertThrows(IllegalArgumentException::class.java) {
                LocalVisionRuntime.validateRequest("", listOf(message, LocalVisionMessage("user", "Hi")))
            }
        }
    }
    @Test fun rejectsEmptyAndUnansweredAssistantConversations() {
        for (messages in listOf(emptyList(), listOf(LocalVisionMessage("user", " ")), listOf(LocalVisionMessage("assistant", "Hi")))) {
            assertThrows(IllegalArgumentException::class.java) { LocalVisionRuntime.validateRequest("", messages) }
        }
    }
    @Test fun rejectsUnboundedHistory() {
        assertThrows(IllegalArgumentException::class.java) {
            LocalVisionRuntime.validateRequest("", List(49) { LocalVisionMessage("user", "Hi") })
        }
    }
}
