package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WhisperModelSettingsInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val prefix = "speech-menu-${UUID.randomUUID()}-"
    private val names = mutableSetOf<String>()
    private val folder = File(base.cacheDir, prefix + "models")
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = folder
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return base.getSharedPreferences(prefix + name, mode)
        }
    }
    @After fun cleanup() {
        names.forEach { base.deleteSharedPreferences(prefix + it) }
        folder.deleteRecursively()
    }

    @Test fun oneRowPerFamilyAndLanguageBrowsingNeverSelectsOrDownloadsAModel() {
        val beforeDownload = WhisperModelDownloads.status.value
        assertFalse(beforeDownload.busy)
        val beforePreferences = isolated.getSharedPreferences("circle_custom", 0).all
        compose.setContent { CompositionLocalProvider(LocalContext provides isolated) {
            MaterialTheme { WhisperModelSettingsDialog {} }
        } }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("speech-family-large-v3-turbo")).fetchSemanticsNodes().size == 1
        }
        for (family in WhisperModelCatalog.families) compose.onAllNodesWithTag("speech-family-${family.id}").assertCountEquals(1)
        compose.onNodeWithTag("speech-language-en").assertIsSelected()
        compose.onNodeWithTag("speech-active-model").assertTextEquals("Active: Small · English")
        compose.onNodeWithTag("speech-language-auto").performScrollTo().performClick().assertIsSelected()
        compose.onAllNodesWithText("Automatic spoken-language detection").assertCountEquals(5)
        compose.onNodeWithTag("speech-active-model").assertTextEquals("Active: Small · English")
        compose.runOnIdle {
            assertEquals(beforePreferences, isolated.getSharedPreferences("circle_custom", 0).all)
            assertEquals(beforeDownload, WhisperModelDownloads.status.value)
            assertEquals("tiny.en", WhisperModel.selection(isolated).profile.id)
            assertFalse("Settings must not prepare or download model files", folder.exists())
        }
    }
}
