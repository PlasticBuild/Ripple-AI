package com.plasticbuild.ripple

import org.junit.Assert.*
import org.junit.Test

class OfflinePdfKeepAliveTest {
    @Test fun onlyTheLiveCapabilityAndSelectedProviderOwnTheWorkspace() {
        val token = OfflinePdfKeepAlive.begin("com.android.chrome")
        try {
            assertTrue(OfflinePdfKeepAlive.hasActiveWorkspace())
            assertTrue(OfflinePdfKeepAlive.active(token, "com.android.chrome"))
            assertFalse(OfflinePdfKeepAlive.active(null, "com.android.chrome"))
            assertFalse(OfflinePdfKeepAlive.active("malformed", "com.android.chrome"))
            assertFalse(OfflinePdfKeepAlive.active("x".repeat(36), "com.android.chrome"))
            assertFalse(OfflinePdfKeepAlive.active(token, "other.browser"))
            assertFalse(OfflinePdfKeepAlive.active(token, null))
        } finally { OfflinePdfKeepAlive.end(token) }
        assertFalse(OfflinePdfKeepAlive.active(token, "com.android.chrome"))
        assertFalse(OfflinePdfKeepAlive.hasActiveWorkspace())
        OfflinePdfKeepAlive.end(token)
    }

    @Test fun closingOneWorkspaceCannotInvalidateItsReplacement() {
        val old = OfflinePdfKeepAlive.begin("com.android.chrome")
        val replacement = OfflinePdfKeepAlive.begin("com.android.chrome")
        try {
            OfflinePdfKeepAlive.end(old); OfflinePdfKeepAlive.end(old)
            assertFalse(OfflinePdfKeepAlive.active(old, "com.android.chrome"))
            assertTrue(OfflinePdfKeepAlive.active(replacement, "com.android.chrome"))
            assertTrue(OfflinePdfKeepAlive.hasActiveWorkspace())
        } finally { OfflinePdfKeepAlive.end(old); OfflinePdfKeepAlive.end(replacement) }
        assertFalse(OfflinePdfKeepAlive.hasActiveWorkspace())
    }
}
