package com.plasticbuild.ripple

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic previews only. No service, history writes, models, permission changes or transport. */
@RunWith(AndroidJUnit4::class)
class PendingChatAttachmentsInstrumentedTest {
    @get:Rule val compose=createComposeRule()
    private fun attachment(name:String)=LumoAttachment(name,listOf(LumoImage("synthetic",Bitmap.createBitmap(40,30,Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) })))
    @Test fun cropThumbnailOpensPreviewAndRemoveKeepsOtherPendingPhotos() {
        val first=attachment("Screen selection");val second=attachment("Other photo")
        val pending=mutableStateListOf(first,second)
        compose.setContent { MaterialTheme {
            PendingChatAttachments(pending,true,Color.White,Brush.linearGradient(listOf(Color.DarkGray,Color.Gray)),Color.LightGray, remove = { pending.remove(it) })
        } }
        compose.onNodeWithContentDescription("Preview unsent Screen selection").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("Unsent image 1").assertIsDisplayed()
        compose.onNodeWithText("Remove unsent attachment").performClick()
        compose.runOnIdle { assertEquals(listOf(second),pending);assertFalse(first.images.single().preview!!.isRecycled) }
        compose.onNodeWithContentDescription("Remove unsent Other photo").assertIsDisplayed()
        compose.onNodeWithContentDescription("Unsent image 1").assertDoesNotExist()
    }
    @Test fun narrowLargeFontComposerKeepsPreviewAndRemoveAccessible() {
        val attachment=attachment("Screen selection")
        val pending=mutableStateListOf(attachment)
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density,1.6f)) {
                Box(Modifier.width(240.dp)) {
                    PendingChatAttachments(pending,true,Color.White,Brush.linearGradient(listOf(Color.DarkGray,Color.Gray)),Color.LightGray, remove = { pending.remove(it) })
                }
            }
        } }
        compose.onNodeWithContentDescription("Preview unsent Screen selection").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("Close attachment preview").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("Remove unsent Screen selection").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(pending.isEmpty()) }
    }
}
