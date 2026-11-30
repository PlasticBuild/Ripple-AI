package com.plasticbuild.ripple.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.ContactsContract
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.R
import com.plasticbuild.ripple.utils.QrResult
import com.plasticbuild.ripple.utils.QrScanner
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Production QR action callbacks with synthetic payloads. No external app is launched. */
@RunWith(AndroidJUnit4::class)
class QrActionsInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val recorded = mutableListOf<Intent>()
    private val context = object : ContextWrapper(base) {
        override fun startActivity(intent: Intent) { recorded += Intent(intent) }
    }

    @Test fun phoneButtonsOpenDialerAndSmsComposerOnlyAfterEachTap() {
        val result = QrScanner.parseResult("TEL:+12025550123")
        compose.setContent { MaterialTheme { QrResultContent(context, result) } }
        compose.runOnIdle { assertTrue(recorded.isEmpty()) }
        compose.onNodeWithText(base.getString(R.string.qr_action_call)).performClick()
        compose.runOnIdle {
            assertEquals(1, recorded.size)
            assertEquals(Intent.ACTION_DIAL, recorded[0].action)
            assertEquals("tel:+12025550123", recorded[0].dataString)
            assertNull(recorded[0].extras)
        }
        compose.onNodeWithText(base.getString(R.string.qr_action_sms)).performClick()
        compose.runOnIdle {
            assertEquals(2, recorded.size)
            assertEquals(Intent.ACTION_SENDTO, recorded[1].action)
            assertEquals("sms:+12025550123", recorded[1].dataString)
            assertNull(recorded[1].extras)
        }
    }

    @Test fun mapsButtonKeepsTheGeoSchemeAndCoordinates() {
        val result = QrScanner.parseResult("GEO:41.0082,28.9784")
        compose.setContent { MaterialTheme { QrResultContent(context, result) } }
        compose.runOnIdle { assertTrue(recorded.isEmpty()) }
        compose.onNodeWithText(base.getString(R.string.qr_action_maps)).performClick()
        compose.runOnIdle {
            assertEquals(1, recorded.size)
            assertEquals(Intent.ACTION_VIEW, recorded.single().action)
            assertEquals("geo:41.0082,28.9784?q=41.0082,28.9784", recorded.single().dataString)
        }
    }

    @Test fun uppercaseWebLinkIsNotDoublePrefixed() {
        val result = QrScanner.parseResult("HTTPS://Example.invalid/Path?q=Case%2BValue")
        compose.setContent { MaterialTheme { QrResultContent(context, result) } }
        compose.runOnIdle { assertTrue(recorded.isEmpty()) }
        compose.onNodeWithText(base.getString(R.string.qr_action_open_link)).performClick()
        compose.runOnIdle {
            assertEquals(1, recorded.size)
            assertEquals(Intent.ACTION_VIEW, recorded.single().action)
            assertEquals("https://Example.invalid/Path?q=Case%2BValue", recorded.single().dataString)
        }
    }

    @Test fun contactCardOnlyOpensEditableInsertUiAfterSaveTap() {
        val result = QrResult.VCard("Synthetic Person", "+12025550123", "qr@example.invalid", "synthetic")
        compose.setContent { MaterialTheme { QrResultContent(context, result) } }
        compose.runOnIdle { assertTrue(recorded.isEmpty()) }
        compose.onNodeWithText(base.getString(R.string.save)).performClick()
        compose.runOnIdle {
            assertEquals(1, recorded.size)
            assertEquals(Intent.ACTION_INSERT, recorded.single().action)
            assertEquals(ContactsContract.RawContacts.CONTENT_TYPE, recorded.single().type)
            assertEquals(result.name, recorded.single().getStringExtra(ContactsContract.Intents.Insert.NAME))
        }
    }
}
