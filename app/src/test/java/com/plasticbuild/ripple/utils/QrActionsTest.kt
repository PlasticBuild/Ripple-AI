package com.plasticbuild.ripple.utils

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.util.AtomicFile
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import com.plasticbuild.ripple.ExternalActivityGuard
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QrActionsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val guardFile get() = AtomicFile(File(app.noBackupFilesDir, "external-activity-leases.json"))

    @Before fun setup() {
        ExternalActivityGuard.resetForTest()
        guardFile.delete()
    }
    @After fun cleanup() {
        ExternalActivityGuard.resetForTest()
        guardFile.delete()
    }

    @Test fun webSchemeCaseIsNormalizedWithoutChangingTheAddressOrAddingAnotherScheme() {
        val tail = "Example.COM/Case%2FSensitive?q=%C4%B0stanbul%20%26%20tea#Part"
        for ((input, expected) in listOf("HTTP://$tail" to "http://$tail", "hTtPs://$tail" to "https://$tail")) {
            val intent = requireNotNull(QrActions.createIntent(input))
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(expected, intent.dataString)
            assertNull(intent.extras)
        }
    }

    @Test fun phoneButtonOpensDialerWithoutCallingOrTurningTheNumberIntoAWebsite() {
        val intent = requireNotNull(QrActions.createIntent("TEL:+1-202-555-0123"))
        assertEquals(Intent.ACTION_DIAL, intent.action)
        assertEquals("tel:+1-202-555-0123", intent.dataString)
        assertEquals("+1-202-555-0123", intent.data!!.schemeSpecificPart)
        assertNotEquals(Intent.ACTION_CALL, intent.action)
    }

    @Test fun smsButtonOpensTheComposerAndPreservesEncodedBodyWithoutSending() {
        val value = "sms:+12025550123?body=Hello%20%26%20goodbye%3F"
        val intent = requireNotNull(QrActions.createIntent(value))
        assertEquals(Intent.ACTION_SENDTO, intent.action)
        assertEquals(value, intent.dataString)
        assertNull(intent.extras)
        assertNotEquals(Intent.ACTION_SEND, intent.action)
    }

    @Test fun mapButtonPreservesCoordinatesAndEncodedPlaceQuery() {
        val value = "geo:41.0082,28.9784?q=41.0082,28.9784%28%C4%B0stanbul%29"
        val intent = requireNotNull(QrActions.createIntent(value.replaceFirst("geo:", "GEO:")))
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(value, intent.dataString)
        assertNull(intent.component)
        assertNull(intent.`package`)
    }

    @Test fun unsupportedSchemesCannotLaunchArbitraryIntentFilesOrContactActions() {
        listOf("intent://x#Intent;action=android.intent.action.CALL;end", "javascript:alert(1)",
            "file:///sdcard/private", "content://contacts/1", "mailto:someone@example.invalid", "market://details?id=x")
            .forEach { assertNull(it, QrActions.createIntent(it)) }
    }

    @Test fun missingSchemesMalformedWebAddressesEmptyTargetsAndControlsAreRejected() {
        listOf("", "  ", "example.com", "http:", "https:///missing-host", "tel:", "sms:", "geo:",
            "tel://123", "sms://123", "https://example.invalid/\nsecret", "tel:123\u0000")
            .forEach { assertNull(it, QrActions.createIntent(it)) }
    }

    @Test fun everySupportedActionRemainsImplicitAndCannotAcquireCallerControlledExtras() {
        listOf("https://example.invalid", "tel:123", "sms:123", "geo:0,0").forEach { value ->
            val intent = requireNotNull(QrActions.createIntent(value))
            assertNull(intent.component); assertNull(intent.`package`); assertNull(intent.extras)
            assertEquals(0, intent.flags)
        }
    }

    @Test fun successfulHandoffAcquiresOneLeaseAndLeavesReleaseToHostResume() {
        val events = mutableListOf<String>()
        val request = requireNotNull(QrActions.createIntent("tel:123"))
        assertTrue(QrActions.handoff(request, enter = { events += "begin"; "lease" },
            leave = { events += "finish:$it" }, start = { assertSame(request, it); events += "start" }))
        assertEquals(listOf("begin", "start"), events)
    }

    @Test fun missingOrBlockedHandlerReleasesOnlyTheAcquiredLease() {
        for (failure in listOf(ActivityNotFoundException(), SecurityException())) {
            val events = mutableListOf<String>()
            assertFalse(QrActions.handoff(requireNotNull(QrActions.createIntent("sms:123")),
                enter = { events += "begin"; "current-lease" }, leave = { events += "finish:$it" },
                start = { events += "start"; throw failure }))
            assertEquals(listOf("begin", "start", "finish:current-lease"), events)
        }
    }

    @Test fun guardFailureDoesNotLaunchOrReleaseAnUnrelatedLease() {
        assertFalse(QrActions.handoff(requireNotNull(QrActions.createIntent("geo:0,0")),
            enter = { throw IllegalStateException("guard unavailable") },
            leave = { fail("No lease was acquired") }, start = { fail("Must not launch") }))
    }

    @Test fun activityWrappedContextUsesSameTaskAndExistingGuardClearsOnReturn() {
        val host = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            assertTrue(QrActions.open(ContextWrapper(host.get()), "tel:123"))
            val intent = requireNotNull(shadowOf(host.get()).nextStartedActivity)
            assertEquals(Intent.ACTION_DIAL, intent.action)
            assertEquals(0, intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
            assertTrue(ExternalActivityGuard.blocksActivation)
            host.pause().resume()
            assertFalse(ExternalActivityGuard.blocksActivation)
        } finally { host.pause().stop().destroy() }
    }

    @Test fun nonActivityContextRetainsRequiredNewTaskFlagWithoutALease() {
        assertTrue(QrActions.open(app, "geo:0,0"))
        val intent = requireNotNull(shadowOf(app).nextStartedActivity)
        assertEquals("geo", intent.data!!.scheme)
        assertNotEquals(0, intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
        assertFalse(ExternalActivityGuard.trackingVisibility)
    }
}
