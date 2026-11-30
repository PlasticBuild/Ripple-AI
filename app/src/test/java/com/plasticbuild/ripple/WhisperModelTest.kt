package com.plasticbuild.ripple

import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class WhisperModelTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var context: Context
    @Before fun setup() {
        val folder = temporary.newFolder()
        context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getNoBackupFilesDir(): File = folder
        }
        context.getSharedPreferences("circle_custom", 0).edit().clear().commit()
    }
    private fun sparse(file: File, bytes: Long) {
        file.parentFile!!.mkdirs()
        RandomAccessFile(file, "rw").use { it.setLength(bytes) }
    }
    /** Only models storage already verified would publish this marker; byte transfers are tested by LocalModelManagerTest. */
    private fun readyFixture(profile: WhisperModelProfile): File {
        val store = WhisperModel.storage(context, profile)
        val target = store.path(profile.fileSpec())
        sparse(target, profile.bytes)
        File(target.parentFile, "installed.txt").writeText("whisper:${WhisperModelCatalog.REVISION}:${profile.id}\n${profile.fileName}:${profile.bytes}:${profile.sha256}")
        assertTrue(store.installed())
        return target
    }
    @Test fun defaultIsIncludedSmallEnglishModelAndSelectionDoesNotPrepareAnyFiles() {
        val profile = WhisperModel.selectedProfile(context)
        assertEquals("tiny.en", profile.id)
        assertEquals("en", WhisperModel.selectedLanguage(context))
        assertTrue(profile.bundled)
        assertEquals(39, profile.parameters.takeWhile(Char::isDigit).toInt())
        assertEquals(WhisperModel.BYTES, profile.bytes)
        assertEquals(WhisperModel.SHA256, profile.sha256)
        assertEquals("speech/${profile.fileName}", WhisperModel.ASSET)
        WhisperModel.select(context, profile.id)
        assertFalse(File(context.noBackupFilesDir, "offline-speech").exists())
    }
    @Test fun allOptionalFilesUsePinnedUpstreamHttpsAndKnownChecksums() {
        val profiles = WhisperModelCatalog.profiles
        assertEquals(9, profiles.size)
        assertEquals(1, profiles.count { it.bundled })
        assertEquals(profiles.size, profiles.map { it.id }.toSet().size)
        assertEquals(setOf("en", "auto"), profiles.map { it.language }.toSet())
        profiles.forEach { profile ->
            val uri = URI(profile.url)
            assertEquals("https", uri.scheme)
            assertEquals("huggingface.co", uri.host)
            assertEquals("/ggerganov/whisper.cpp/resolve/${WhisperModelCatalog.REVISION}/${profile.fileName}", uri.path)
            assertTrue(profile.sha256.matches(Regex("[a-f0-9]{64}")))
            assertTrue(profile.fileName.matches(Regex("ggml-[a-z0-9.-]+-q5_[01]\\.bin")))
            assertTrue(profile.bytes in 30_000_000L..600_000_000L)
        }
    }
    @Test fun selectingMissingPackDoesNotDownloadOrChangeTheDefault() {
        val failure = assertThrows(IOException::class.java) { WhisperModel.select(context, "base.en") }
        assertTrue(failure.message.orEmpty().contains("Download"))
        assertEquals("tiny.en", WhisperModel.selectedProfile(context).id)
        assertFalse(File(context.noBackupFilesDir, "offline-speech").exists())
    }
    @Test fun savedMissingPackFailsInsteadOfSilentlyUsingAnotherRecognizer() {
        context.getSharedPreferences("circle_custom", 0).edit().putString("offline_speech_model_id", "tiny").commit()
        assertEquals("auto", WhisperModel.selectedLanguage(context))
        assertThrows(IOException::class.java) { WhisperModel.resolveSelected(context) }
        assertFalse(WhisperModel.bundledFile(context).exists())
    }
    @Test fun modelAndLanguageAreOneSnapshotEvenWhenTheSelectionChangesLater() {
        val multilingual = WhisperModelCatalog.profile("tiny")!!
        val target = readyFixture(multilingual)
        WhisperModel.select(context, multilingual.id)
        val captured = WhisperModel.resolveSelected(context)
        WhisperModel.select(context, "tiny.en")
        assertEquals(target, captured.file)
        assertEquals("auto", captured.language)
        assertEquals(multilingual, captured.profile)
        assertEquals("en", WhisperModel.selectedLanguage(context))
    }
    @Test fun independentBundledPreparationNeverFollowsAMultilingualSelection() {
        context.getSharedPreferences("circle_custom", 0).edit().putString("offline_speech_model_id", "tiny").commit()
        sparse(WhisperModel.bundledFile(context), WhisperModel.BYTES)
        val bundled = WhisperModel.ensureBundled(context)
        assertEquals(WhisperModel.bundledFile(context), bundled)
        assertEquals(WhisperModel.BYTES, bundled.length())
        assertEquals("tiny", WhisperModel.selectedProfile(context).id)
    }
    @Test fun corruptedOrUnknownSavedChoicesDoNotBecomeArbitraryFilePaths() {
        assertThrows(IllegalArgumentException::class.java) { WhisperModel.select(context, "../../private") }
        context.getSharedPreferences("circle_custom", 0).edit().putString("offline_speech_model_id", "../../private").commit()
        assertThrows(IOException::class.java) { WhisperModel.ensure(context) }
        context.getSharedPreferences("circle_custom", 0).edit().putInt("offline_speech_model_id", 7).commit()
        assertThrows(IOException::class.java) { WhisperModel.selectedProfile(context) }
        assertFalse(File(context.noBackupFilesDir, "offline-speech").exists())
    }
    @Test fun deletingSelectedOptionalPackReturnsToIncludedEnglishAndPreservesOtherModels() {
        val tiny = WhisperModelCatalog.profile("tiny")!!
        val base = WhisperModelCatalog.profile("base.en")!!
        val tinyFile = readyFixture(tiny)
        val baseFile = readyFixture(base)
        WhisperModel.select(context, tiny.id)
        WhisperModel.deleteFiles(context, tiny)
        assertFalse(tinyFile.exists())
        assertEquals("tiny.en", WhisperModel.selectedProfile(context).id)
        assertTrue(baseFile.isFile)
        assertTrue(WhisperModel.storage(context, base).installed())
    }
    @Test fun clearingPreparedDefaultDoesNotDisableIncludedModelOrChangeChatModelSettings() {
        sparse(WhisperModel.bundledFile(context), WhisperModel.BYTES)
        context.getSharedPreferences("circle_custom", 0).edit().putString("local_ai_model_profile", "balanced").commit()
        WhisperModel.deleteFiles(context, WhisperModelCatalog.bundled)
        assertFalse(WhisperModel.bundledFile(context).exists())
        assertEquals("tiny.en", WhisperModel.selectedProfile(context).id)
        assertEquals("balanced", context.getSharedPreferences("circle_custom", 0).getString("local_ai_model_profile", null))
        assertTrue(WhisperModelDownloads.inventory(context).first().ready)
    }
    @Test fun largerModelAdmissionReservesHeadroomWithoutChangingTheChoice() {
        for (id in listOf("base.en", "base", "small.en", "small", "medium.en", "medium", "large-v3-turbo")) {
            val model = WhisperModelCatalog.profile(id)!!
            assertFalse(WhisperModel.permitsMemory(model, model.minimumAvailableMemory - 1L, false))
            assertFalse(WhisperModel.permitsMemory(model, model.minimumAvailableMemory * 2L, true))
            assertTrue(WhisperModel.permitsMemory(model, model.minimumAvailableMemory, false))
        }
    }

    @Test fun allLegacyChoicesRetainTheirLanguageAndIdentityWithoutWritingNewPreferences() {
        val preferences = context.getSharedPreferences("circle_custom", 0)
        for (id in listOf("tiny.en", "tiny", "base.en", "base", "small.en", "small")) {
            preferences.edit().clear().putString("offline_speech_model_id", id).commit()
            val before = preferences.all
            val selected = WhisperModel.selection(context)
            assertEquals(id, selected.profile.id)
            assertEquals(if (id.endsWith(".en")) "en" else "auto", selected.language)
            assertEquals(before, preferences.all)
        }
        assertFalse(File(context.noBackupFilesDir, "offline-speech").exists())
    }

    @Test fun oneVerifiedMultilingualFileSupportsExplicitEnglishWithoutAnotherDownload() {
        val profile = WhisperModelCatalog.profile("tiny")!!
        val target = readyFixture(profile)
        WhisperModel.select(context, profile.id, "en")
        val english = WhisperModel.selection(context)
        WhisperModel.select(context, profile.id, "auto")
        val multilingual = WhisperModel.selection(context)
        assertEquals(english.profile, multilingual.profile)
        assertEquals("en", english.language)
        assertEquals("auto", multilingual.language)
        assertEquals(target, WhisperModel.storage(context, multilingual.profile).path(profile.fileSpec()))
        assertEquals(setOf(profile.fileName, "installed.txt"), target.parentFile!!.list()!!.toSet())
    }

    @Test fun invalidLanguageNeverChangesTheSelectedModelOrBecomesAnUncheckedNativeArgument() {
        WhisperModel.select(context, "tiny.en")
        val preferences = context.getSharedPreferences("circle_custom", 0)
        val before = preferences.all
        assertThrows(IllegalArgumentException::class.java) { WhisperModel.select(context, "tiny.en", "auto") }
        assertThrows(IllegalArgumentException::class.java) { WhisperModel.select(context, "tiny.en", "fr") }
        assertEquals(before, preferences.all)
        preferences.edit().putString("offline_speech_model_language", "auto").commit()
        assertThrows(IOException::class.java) { WhisperModel.selection(context) }
        preferences.edit().putInt("offline_speech_model_language", 7).commit()
        assertThrows(IOException::class.java) { WhisperModel.selection(context) }
    }

    @Test fun allNewOptionalModelsRequireVerifiedStorageBeforeSelection() {
        for (id in listOf("medium.en", "medium", "large-v3-turbo")) {
            assertThrows(IOException::class.java) { WhisperModel.select(context, id) }
            assertEquals("tiny.en", WhisperModel.selection(context).profile.id)
        }
        assertFalse(File(context.noBackupFilesDir, "offline-speech").exists())
    }
}
