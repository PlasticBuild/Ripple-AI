package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class MainChatTaskPolicyTest {
    private val previous = MainChatTaskIdentity(42, "9d3a0fa2-f7aa-4264-a12a-21f3bfdf526d", 6)

    @Test fun removedTaskThenRelaunchStartsAnotherSession() {
        val result = MainChatTaskPolicy.enter(previous, 43, null, 6, setOf(43))
        assertTrue(result.fresh); assertNotEquals(previous.token, result.identity.token)
        assertEquals(43, result.identity.taskId)
    }
    @Test fun ordinaryTaskResumeOrRecreatedActivityWithoutSavedStateKeepsChat() {
        val result = MainChatTaskPolicy.enter(previous, 42, null, 6, setOf(42))
        assertFalse(result.fresh); assertEquals(previous.token, result.identity.token)
    }
    @Test fun rotationAndProcessRecreationUseSavedTaskToken() {
        val result = MainChatTaskPolicy.enter(previous, 42, previous.token, 6, emptySet())
        assertFalse(result.fresh); assertEquals(previous.token, result.identity.token)
    }
    @Test fun restoredAndroidTaskCanKeepChatIfTaskNumberChanged() {
        assertFalse(MainChatTaskPolicy.enter(previous, 51, previous.token, 7, setOf(51)).fresh)
    }
    @Test fun iconAliasLaunchDoesNotResetWhileOriginalTaskStillExists() {
        val result = MainChatTaskPolicy.enter(previous, 43, null, 6, setOf(42,43))
        assertFalse(result.fresh); assertEquals(previous.token, result.identity.token)
    }
    @Test fun reusedTaskNumberAfterRebootIsNotAnOldSessionWithoutSavedState() {
        assertTrue(MainChatTaskPolicy.enter(previous, 42, null, 7, setOf(42)).fresh)
    }
    @Test fun firstLaunchIsFreshButSavedStateCanRecoverBeforePreferenceCommit() {
        assertTrue(MainChatTaskPolicy.enter(null, 42, null, 6, setOf(42)).fresh)
        assertFalse(MainChatTaskPolicy.enter(null, 42, previous.token, 6, setOf(42)).fresh)
    }
    @Test fun malformedSavedTokenCannotRestoreARemovedTask() {
        val result = MainChatTaskPolicy.enter(previous, 43, "not-a-session", 6, setOf(43))
        assertTrue(result.fresh); assertTrue(MainChatTaskSession.validToken(result.identity.token))
    }
    @Test fun finishRequiresTheCurrentTaskAndExactSessionToken() {
        assertTrue(MainChatTaskPolicy.owns(previous, 42, previous.token))
        assertFalse(MainChatTaskPolicy.owns(previous, 43, previous.token))
        assertFalse(MainChatTaskPolicy.owns(previous, 42, "7abe1544-793a-433d-916d-cf919e4a185d"))
        assertFalse(MainChatTaskPolicy.owns(previous, 42, null))
        assertFalse(MainChatTaskPolicy.owns(null, 42, previous.token))
    }
}
