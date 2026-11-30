/* PlasticBuild additions, GPL-3.0-or-later. */
package com.plasticbuild.ripple.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises actual pointer dispatch, including a final position carried only by ACTION_UP. */
@RunWith(AndroidJUnit4::class)
class ChatTransferDialogInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun coalescedFinalUpConfirmsOnlyAfterARealThumbDrag() {
        var density = 1f
        var continued = 0
        var startedNew = 0
        compose.setContent {
            density = LocalDensity.current.density
            MaterialTheme {
                ChatTransferDialog(
                    title = "Switch assistant",
                    explanation = "Continue this conversation or start a new chat.",
                    canContinue = true,
                    canStartNew = true,
                    onDismiss = {},
                    onContinue = { continued++ },
                    onNewChat = { startedNew++ }
                )
            }
        }
        val slider = compose.onNodeWithContentDescription("Slide right to continue chat")
        compose.waitForIdle()
        val sliderSize = slider.fetchSemanticsNode().size

        // A far-end track tap must not activate the explicit accessibility action.
        slider.performTouchInput {
            down(Offset(sliderSize.width - 4f * density, sliderSize.height / 2f))
            up()
        }
        compose.runOnIdle { assertEquals(0, continued) }

        // A down/up-only jump has no touch-slop-qualified drag, even if UP is at the end.
        slider.performTouchInput {
            val start = Offset(28f * density, sliderSize.height / 2f)
            val travel = sliderSize.width - 56f * density
            assertTrue("Slider needs positive travel", travel > 0f)
            down(start)
            updatePointerTo(0, start + Offset(travel, 0f))
            up()
        }
        compose.runOnIdle { assertEquals(0, continued) }

        // Short drags return to the beginning and leave both actions available.
        slider.performTouchInput {
            val start = Offset(28f * density, sliderSize.height / 2f)
            val travel = sliderSize.width - 56f * density
            down(start)
            moveTo(start + Offset(travel * .45f, 0f), delayMillis = 100L)
            up()
        }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(0, continued) }

        slider.performTouchInput {
            val start = Offset(28f * density, sliderSize.height / 2f)
            val travel = sliderSize.width - 56f * density
            down(start)
            // The last MOVE is below 95%; only the final UP reaches the edge.
            moveTo(start + Offset(travel * .84f, 0f), delayMillis = 100L)
            // Unlike moveTo, this updates the next event's position without emitting a MOVE.
            updatePointerTo(0, start + Offset(travel, 0f))
            up()
        }
        compose.runOnIdle {
            assertEquals(1, continued)
            assertEquals(0, startedNew)
        }
        slider.assertIsNotEnabled()
        compose.onNodeWithText("New chat").assertIsNotEnabled()
    }
}
