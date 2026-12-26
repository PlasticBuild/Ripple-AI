package com.plasticbuild.ripple.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.plasticbuild.ripple.LocalModelManager

@RunWith(AndroidJUnit4::class)
class FusionDownloadDialogInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun openingAndClosingWithNoModelsNeverDownloads() {
        var downloads = 0; var continued = 0; var dismissed = 0
        compose.setContent { MaterialTheme { FusionDownloadDialog(LocalModelManager.standardProfiles, false,
            { downloads++ }, { continued++ }, { dismissed++ }) } }
        compose.runOnIdle { assertEquals(0, downloads); assertEquals(0, continued) }
        compose.onNodeWithContentDescription("Close Fusion setup").performClick()
        compose.runOnIdle { assertEquals(1, dismissed); assertEquals(0, downloads) }
    }

    @Test fun keepingSingleModelModeDoesNotStartDownloadsEvenWhenNoModelExists() {
        var downloads = 0; var continued = 0
        compose.setContent { MaterialTheme { FusionDownloadDialog(LocalModelManager.standardProfiles, false,
            { downloads++ }, { continued++ }, {}) } }
        LocalModelManager.standardProfiles.forEach { required ->
            compose.onNodeWithText("${required.title} · ${required.megabytes} MB").performScrollTo().assertIsDisplayed()
        }
        LocalModelManager.profiles.filterNot { it in LocalModelManager.standardProfiles }.forEach { optional ->
            compose.onNodeWithText("${optional.title} · ${optional.megabytes} MB").assertDoesNotExist()
        }
        compose.onNodeWithText("Keep single model mode").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, continued); assertEquals(0, downloads) }
    }

    @Test fun onlyExplicitDownloadActionInvokesTheQueueOnce() {
        var downloads = 0
        compose.setContent { MaterialTheme { FusionDownloadDialog(LocalModelManager.standardProfiles.take(1), true,
            { downloads++ }, {}, {}) } }
        val button = compose.onNodeWithText("Download standard models")
        button.performScrollTo().performClick()
        button.performClick()
        compose.runOnIdle { assertEquals(1, downloads) }
    }

    @Test fun standaloneDownloadConfirmationDoesNotImplyFusionOrStartOnDismiss() {
        var downloads = 0; var dismissed = 0
        compose.setContent { MaterialTheme { FusionDownloadDialog(LocalModelManager.standardProfiles, false,
            { downloads++ }, {}, { dismissed++ }, forFusion = false) } }
        compose.onNodeWithText("Standard model downloads").assertIsDisplayed()
        assertEquals(listOf("quality", "bonsai2_4b_q2"), LocalModelManager.standardProfiles.map { it.id })
        LocalModelManager.standardProfiles.forEach { required ->
            compose.onNodeWithText("${required.title} · ${required.megabytes} MB").performScrollTo().assertIsDisplayed()
        }
        LocalModelManager.profiles.filterNot { it in LocalModelManager.standardProfiles }.forEach { optional ->
            compose.onNodeWithText("${optional.title} · ${optional.megabytes} MB").assertDoesNotExist()
        }
        compose.onNodeWithContentDescription("Close model downloads").performClick()
        compose.runOnIdle { assertEquals(0, downloads); assertEquals(1, dismissed) }
    }
}
