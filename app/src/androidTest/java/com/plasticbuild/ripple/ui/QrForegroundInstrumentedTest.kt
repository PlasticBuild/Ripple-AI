package com.plasticbuild.ripple.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.R
import com.plasticbuild.ripple.utils.QrResult
import com.plasticbuild.ripple.utils.QrResultWithBounds
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Actual sheet/decoder with generated pixels and local lifecycle events; no launch/network/OCR. */
@RunWith(AndroidJUnit4::class)
class QrForegroundInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private class Host : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }
    private val host = Host()
    private val shown = mutableStateOf(true)
    private val image = mutableStateOf<Bitmap?>(null)
    private val supplied = mutableStateOf<List<QrResultWithBounds>>(emptyList())
    private val paused = "QR scan paused. Tap Retry to continue."

    private fun qr(text: String): Bitmap {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 256, 256)
        val pixels = IntArray(256 * 256) { index -> if (matrix[index % 256, index / 256]) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(pixels, 256, 256, Bitmap.Config.ARGB_8888)
    }
    private fun open(bitmap: Bitmap?, state: Lifecycle.State) {
        compose.runOnUiThread { image.value = bitmap; host.lifecycle.currentState = state }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides host) {
                MaterialTheme {
                    if (shown.value) QrCodeResultSheet(context, image.value, onDismiss = { shown.value = false }, initialResults = supplied.value)
                }
            }
        }
    }
    private fun move(state: Lifecycle.State) = compose.runOnIdle { host.lifecycle.currentState = state }
    private fun awaitText(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text).assertIsDisplayed()
    }
    // PlainTextResult displays the full payload inside literal quotation marks.
    private fun plainText(payload: String) = "\"$payload\""
    private fun noFalseEmpty() {
        compose.onNodeWithText(context.getString(R.string.qr_title_not_found)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.qr_not_found)).assertDoesNotExist()
    }

    @Test fun pausedEntryRequiresExplicitRetryAndKeepsCompletedResultAcrossPause() {
        val payload = "Synthetic QR foreground one"
        open(qr(payload), Lifecycle.State.STARTED)
        awaitText(paused)
        noFalseEmpty()
        move(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        compose.onNodeWithText(paused).assertIsDisplayed()
        compose.onNodeWithText(plainText(payload)).assertDoesNotExist()
        compose.onNodeWithText("Retry").performClick()
        awaitText(plainText(payload))
        compose.onNodeWithText("Retry").assertDoesNotExist()
        move(Lifecycle.State.STARTED)
        compose.onNodeWithText(plainText(payload)).assertIsDisplayed()
        move(Lifecycle.State.RESUMED)
        compose.onNodeWithText(plainText(payload)).assertIsDisplayed()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        noFalseEmpty()
    }

    @Test fun resumedEntryStartsNormallyAndReplacementCannotShowOldCropResult() {
        val first = "Synthetic first crop"
        val second = "Synthetic replacement crop"
        open(qr(first), Lifecycle.State.RESUMED)
        awaitText(plainText(first)) // Ordinary foreground opening still scans without a Retry click.
        move(Lifecycle.State.STARTED)
        compose.runOnIdle { image.value = qr(second) }
        awaitText(paused)
        compose.onNodeWithText(plainText(first)).assertDoesNotExist()
        noFalseEmpty()
        move(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        compose.onNodeWithText(plainText(second)).assertDoesNotExist()
        compose.onNodeWithText("Retry").performClick()
        awaitText(plainText(second))
        compose.onNodeWithText(plainText(first)).assertDoesNotExist()
        compose.onNodeWithContentDescription("Close QR scan").performClick()
        compose.onNodeWithText(plainText(second)).assertDoesNotExist()
        move(Lifecycle.State.STARTED)
        move(Lifecycle.State.RESUMED)
        compose.onNodeWithContentDescription("Close QR scan").assertDoesNotExist()
    }

    @Test fun successfulEmptyResultStaysCompleteWhenReturningToForeground() {
        open(Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }, Lifecycle.State.RESUMED)
        val empty = context.getString(R.string.qr_not_found)
        awaitText(empty)
        move(Lifecycle.State.STARTED)
        move(Lifecycle.State.RESUMED)
        compose.onNodeWithText(empty).assertIsDisplayed()
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test fun unavailableCaptureIsAnErrorNotACompletedEmptyScan() {
        open(null, Lifecycle.State.RESUMED)
        awaitText("No captured image is available. Close this scan and capture again.")
        noFalseEmpty()
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }
    @Test fun replacedCompletedInputCannotRetainAnotherCapturesText() {
        fun result(text: String) = listOf(QrResultWithBounds(QrResult.PlainText(text), text, null))
        supplied.value = result("Completed first capture")
        open(null, Lifecycle.State.STARTED)
        awaitText(plainText("Completed first capture")) // Supplied completed data requires no foreground worker.
        compose.runOnIdle { supplied.value = result("Completed second capture") }
        awaitText(plainText("Completed second capture"))
        compose.onNodeWithText(plainText("Completed first capture")).assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

}
