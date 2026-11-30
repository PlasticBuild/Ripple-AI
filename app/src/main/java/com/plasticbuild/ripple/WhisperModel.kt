package com.plasticbuild.ripple

import android.content.Context
import android.app.ActivityManager
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class PreparedWhisperModel(val file: File, val language: String, val profile: WhisperModelProfile)
internal data class WhisperModelSelection(val profile: WhisperModelProfile, val language: String)

/** The packaged speech model is copied only when voice is used; audio is never written here. */
internal object WhisperModel {
    const val ASSET = "speech/ggml-tiny.en-q5_1.bin"
    const val BYTES = 32_166_155L
    const val SHA256 = "c77c5766f1cef09b6b7d47f21b546cbddd4157886b3b5d6d4f709e91e66c7c2b"
    private const val SELECTED = "offline_speech_model_id"
    private const val LANGUAGE = "offline_speech_model_language"
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()

    /** One SharedPreferences snapshot captures both weight identity and recognition language. */
    fun selection(context: Context): WhisperModelSelection {
        val saved = runCatching { context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).all }.getOrElse {
                throw IOException("Your speech model choice is unavailable. Choose a speech recognition model in Settings.")
            }
        val id = if (saved.containsKey(SELECTED)) saved[SELECTED] as? String else WhisperModelCatalog.DEFAULT_ID
        val profile = WhisperModelCatalog.profile(id.orEmpty())
            ?: throw IOException("Your speech model choice is unavailable. Choose a speech recognition model in Settings.")
        // Existing choices retain their previous en/auto behavior until explicitly selected again.
        val language = if (saved.containsKey(LANGUAGE)) saved[LANGUAGE] as? String else profile.language
        if (language == null || WhisperLanguageMode.fromLanguage(language) == null || profile.englishOnly && language != "en")
            throw IOException("Your speech language choice is unavailable. Choose English or Multilingual in Settings.")
        return WhisperModelSelection(profile, language)
    }
    fun selectedProfile(context: Context): WhisperModelProfile = selection(context).profile
    fun selectedLanguage(context: Context): String = selection(context).language
    fun select(context: Context, id: String, language: String? = null) {
        val profile = WhisperModelCatalog.profile(id) ?: throw IllegalArgumentException("Unknown speech model")
        val selectedLanguage = language ?: profile.language
        require(WhisperLanguageMode.fromLanguage(selectedLanguage) != null && (!profile.englishOnly || selectedLanguage == "en")) {
            "Unsupported speech model language"
        }
        if (!profile.bundled && !storage(context, profile).installed())
            throw IOException("Download and verify this speech model before selecting it.")
        context.getSharedPreferences("circle_custom", Context.MODE_PRIVATE).edit()
            .putString(SELECTED, id).putString(LANGUAGE, selectedLanguage).apply()
        changes.value++
    }
    /** Capture the file and language together, so a later settings change cannot mix model choices. */
    fun resolveSelected(context: Context): PreparedWhisperModel {
        val selected = selection(context)
        val profile = selected.profile
        val model = if (profile.bundled) ensureBundled(context) else {
            val store = storage(context, profile)
            if (!store.installed()) throw IOException("The selected speech model is missing or incomplete. Redownload it in Settings, or choose Small English (Whisper Tiny).")
            checkMemory(context, profile)
            store.path(profile.fileSpec())
        }
        return PreparedWhisperModel(model, selected.language, profile)
    }
    fun ensure(context: Context): File = resolveSelected(context).file

    internal fun storage(context: Context, profile: WhisperModelProfile): LocalModelStorage {
        require(WhisperModelCatalog.profile(profile.id) == profile && !profile.bundled) { "Unknown downloadable speech model" }
        return LocalModelStorage(File(context.noBackupFilesDir, "offline-speech/downloads/${profile.id}"),
            listOf(profile.fileSpec()), "whisper:${WhisperModelCatalog.REVISION}:${profile.id}")
    }
    private fun checkMemory(context: Context, profile: WhisperModelProfile) {
        if (profile.minimumAvailableMemory == 0L) return
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: throw IOException("Available memory could not be checked. Choose Small English (Whisper Tiny) for speech recognition.")
        val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        if (!permitsMemory(profile, info.availMem, info.lowMemory))
            throw IOException("Not enough free memory for ${profile.title}. Close other apps or choose Small English (Whisper Tiny) in Settings.")
    }
    internal fun permitsMemory(profile: WhisperModelProfile, availableBytes: Long, lowMemory: Boolean): Boolean =
        profile.minimumAvailableMemory == 0L || (!lowMemory && availableBytes >= profile.minimumAvailableMemory)
    @Synchronized fun ensureBundled(context: Context): File {
        val folder = File(context.noBackupFilesDir, "offline-speech").apply { mkdirs() }
        val model = bundledFile(context)
        if (model.isFile && model.length() == BYTES) return model
        val temporary = File(folder, "model.partial")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            context.assets.open(ASSET).use { input -> temporary.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) { val size = input.read(buffer); if (size < 0) break; output.write(buffer, 0, size); digest.update(buffer, 0, size) }
            } }
            check(temporary.length() == BYTES && digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == SHA256) { "Offline speech model verification failed" }
            check(temporary.renameTo(model)) { "Offline speech model could not be prepared" }
            return model
        } finally { temporary.delete() }
    }
    internal fun bundledFile(context: Context) = File(context.noBackupFilesDir, "offline-speech/tiny.en-q5_1-$SHA256.bin")
    @Synchronized internal fun deleteFiles(context: Context, profile: WhisperModelProfile) {
        require(WhisperModelCatalog.profile(profile.id) == profile) { "Unknown speech model" }
        if (profile.bundled) {
            val file = bundledFile(context)
            if (file.exists() && !file.delete()) throw IOException("The prepared speech model could not be removed.")
        } else {
            storage(context, profile).delete()
            if (runCatching { selectedProfile(context).id }.getOrNull() == profile.id)
                select(context, WhisperModelCatalog.DEFAULT_ID)
        }
        changes.value++
    }
}
