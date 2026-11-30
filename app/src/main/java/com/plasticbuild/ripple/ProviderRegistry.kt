package com.plasticbuild.ripple

import android.content.Context
import android.util.AtomicFile
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties

enum class ProviderKind { LUMO, LOCAL, OPENAI, GEMINI, CLAUDE, GROK, OPENAI_COMPATIBLE, BRAVE_WEBSITE, LM_STUDIO, GOOGLE_WEBSITE, DUCK_WEBSITE }

data class ProviderRecord(
    val id: String, val title: String, val kind: ProviderKind,
    val model: String = "", val endpoint: String = "", val vision: Boolean = kind !in setOf(ProviderKind.LM_STUDIO, ProviderKind.GOOGLE_WEBSITE, ProviderKind.DUCK_WEBSITE),
    val enabled: Boolean = true, val localModelId: String = "",
    val preferredModel: String = "",
) {
    val provider: ChatProvider get() = ChatProvider.fromKey(id)
    val effectiveModel: String get() = preferredModel.ifBlank { model }
    val userOwnedServer: Boolean get() = kind == ProviderKind.LM_STUDIO
}

/** Stable profile IDs retain history/memory ownership when a model choice changes. */
object ProviderRegistry {
    private val builtins = listOf(ProviderRecord("lumo", "Lumo", ProviderKind.LUMO), ProviderRecord("local", "Local AI", ProviderKind.LOCAL), ProviderRecord("ask_brave", AskBraveBrowser.NAME, ProviderKind.BRAVE_WEBSITE, vision = false),
        ProviderRecord("google_ai", "Google AI", ProviderKind.GOOGLE_WEBSITE, vision = true),
        ProviderRecord("duck_ai", DuckAiWebsiteContract.NAME, ProviderKind.DUCK_WEBSITE, vision = false))
    private fun builtins(context: Context) = builtins.map { record ->
        if (record.kind == ProviderKind.DUCK_WEBSITE) record.copy(vision = DuckAiWebsiteContract.models
            .firstOrNull { it.id == DuckAiSettings.model(context) }?.imageControl == true) else record
    }
    internal fun refreshWebsiteCapabilities(context: Context) {
        val duck = builtins(context).first { it.kind == ProviderKind.DUCK_WEBSITE }
        current.value = current.value.map { if (it.kind == ProviderKind.DUCK_WEBSITE) duck else it }
    }
    private val current = MutableStateFlow(builtins)
    val records = current.asStateFlow()
    private val lock = Mutex()
    internal var secrets: ProviderSecretStore = EncryptedProviderSecrets
    internal fun validId(id: String) = id.matches(Regex("[a-z][a-z0-9_-]{0,63}"))
    internal fun title(id: String) = current.value.firstOrNull { it.id == id }?.title ?: "Unavailable provider"
    internal fun isLocal(id: String) = id == "local" || current.value.firstOrNull { it.id == id }?.kind == ProviderKind.LOCAL
    private fun file(context: Context) = File(context.noBackupFilesDir, "ai-providers.json")

    suspend fun refresh(context: Context) = withContext(Dispatchers.IO) { lock.withLock { current.value = builtins(context) + read(context) } }
    suspend fun resolve(context: Context, id: String): ProviderRecord? = withContext(Dispatchers.IO) {
        lock.withLock { val all = builtins(context) + read(context); current.value = all; all.firstOrNull { it.id == id } }
    }
    suspend fun addOnline(context: Context, title: String, kind: ProviderKind, model: String,
        apiKey: String, endpoint: String = "", vision: Boolean = kind != ProviderKind.LM_STUDIO): ProviderRecord = withContext(Dispatchers.IO) { lock.withLock {
        require(kind !in setOf(ProviderKind.LUMO, ProviderKind.LOCAL, ProviderKind.BRAVE_WEBSITE, ProviderKind.GOOGLE_WEBSITE, ProviderKind.DUCK_WEBSITE)) { "Choose an API provider." }
        require(title.trim().length in 1..60 && title.none { it.isISOControl() }) { "Choose a short provider name." }
        require(model.trim().length in 1..160 && model.none { it.isISOControl() }) { "Enter the model ID from your provider." }
        require(apiKey.length in 8..8192 && apiKey.none { it.isISOControl() }) { "Enter a valid API key." }
        val record = ProviderRecord("custom_" + UUID.randomUUID().toString(), title.trim(), kind, model.trim(), endpoint(kind, endpoint), vision)
        val old = read(context)
        secrets.write(context, record.id, apiKey)
        try { write(context, old + record) }
        catch (failure: Throwable) { runCatching { secrets.delete(context, record.id) }; throw failure }
        current.value = builtins(context) + old + record
        record
    } }
    suspend fun addLocal(context: Context, title: String, localModelId: String): ProviderRecord = withContext(Dispatchers.IO) { lock.withLock {
        require(title.trim().length in 1..60 && title.none { it.isISOControl() }) { "Choose a short provider name." }
        require(runCatching { UUID.fromString(localModelId).toString() == localModelId }.getOrDefault(false)) { "Choose an imported local model." }
        if (ImportedLocalModels.files(context, localModelId) == null) throw IOException("The imported model is unavailable. Import it before adding this assistant.")
        val record = ProviderRecord("custom_" + UUID.randomUUID().toString(), title.trim(), ProviderKind.LOCAL, localModelId = localModelId)
        val updated = read(context) + record
        write(context, updated); current.value = builtins(context) + updated
        record
    } }
    /** Removing a connection never deletes chats, photos or memory owned by it. */
    suspend fun updateModel(context: Context, id: String, model: String, verifiedVision: Boolean? = null) = withContext(Dispatchers.IO) { lock.withLock {
        require(model.trim().length in 1..160 && model.none(Char::isISOControl)) { "Choose an exact provider model ID." }
        val old = read(context)
        val record = old.firstOrNull { it.id == id } ?: throw IOException("This connection was removed.")
        require(record.kind !in setOf(ProviderKind.LOCAL, ProviderKind.LUMO)) { "This connection does not expose an API model picker." }
        val updated = old.map { if (it.id == id) it.copy(model = model.trim(), preferredModel = "",
            vision = if (it.userOwnedServer) verifiedVision == true else it.vision) else it }
        write(context, updated); current.value = builtins(context) + updated
    } }

    /** A preference only overrides the saved exact model ID until toggled off. */
    suspend fun togglePreferredModel(context: Context, id: String, model: String): String = withContext(Dispatchers.IO) { lock.withLock {
        require(model.length in 1..160 && model == model.trim() && model.none(Char::isISOControl)) { "Choose an exact provider model ID." }
        val old = read(context)
        val record = old.firstOrNull { it.id == id } ?: throw IOException("This connection was removed.")
        require(record.kind !in setOf(ProviderKind.LOCAL, ProviderKind.LUMO))
        val preferred = if (record.preferredModel == model) "" else model
        val updated = old.map { if (it.id == id) it.copy(preferredModel = preferred, vision = if (it.userOwnedServer) false else it.vision) else it }
        write(context, updated); current.value = builtins(context) + updated
        preferred
    } }

    suspend fun remove(context: Context, id: String) = withContext(Dispatchers.IO) { lock.withLock {
        require(id !in setOf("lumo", "local", "ask_brave", "google_ai", "duck_ai") && validId(id))
        val updated = read(context).filterNot { it.id == id }
        write(context, updated); current.value = builtins(context) + updated
        secrets.delete(context, id)
    } }
    internal suspend fun credential(context: Context, id: String): String = withContext(Dispatchers.IO) {
        secrets.read(context, id) ?: throw IOException("This provider needs an API key. Add its connection again in Settings.")
    }
    internal fun endpoint(kind: ProviderKind, supplied: String): String {
        val expected = when (kind) {
            ProviderKind.OPENAI -> "https://api.openai.com/v1"
            ProviderKind.GEMINI -> "https://generativelanguage.googleapis.com/v1beta"
            ProviderKind.CLAUDE -> "https://api.anthropic.com/v1"
            ProviderKind.GROK -> "https://api.x.ai/v1"
            ProviderKind.OPENAI_COMPATIBLE -> supplied.trim().trimEnd('/')
            ProviderKind.LM_STUDIO -> supplied.trim().trimEnd('/').let {
                if (it.endsWith("/v1")) it else "$it/v1"
            }
            else -> throw IllegalArgumentException("This provider doesn't use an API endpoint.")
        }
        require(kind in setOf(ProviderKind.OPENAI_COMPATIBLE, ProviderKind.LM_STUDIO) || supplied.isBlank() || supplied.trimEnd('/') == expected) { "Use this provider's official API endpoint." }
        val uri = try { URI(expected) } catch (_: Exception) { throw IllegalArgumentException("Enter a valid HTTPS API base URL.") }
        require(expected.length <= 2048 && uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            (uri.port == -1 || uri.port in 1..65535)) { "Use an HTTPS API base URL without credentials or query parameters." }
        return expected
    }
    private fun read(context: Context): List<ProviderRecord> {
        val target = file(context)
        if (!target.exists() && !File(target.path + ".bak").exists()) return emptyList()
        val bytes = AtomicFile(target).openRead().use { input ->
            val output = java.io.ByteArrayOutputStream(); val buffer = ByteArray(4096)
            while (true) { val n = input.read(buffer); if (n < 0) break; if (output.size() + n > 512 * 1024) throw IOException("The provider registry is too large."); output.write(buffer, 0, n) }; output.toByteArray()
        }
        val json = JSONObject(bytes.toString(Charsets.UTF_8)); require(json.getInt("version") == 1)
        val rows = json.getJSONArray("providers")
        val result = (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            ProviderRecord(row.getString("id"), row.getString("title"), ProviderKind.valueOf(row.getString("kind")), row.getString("model"), row.getString("endpoint"), row.optBoolean("vision", row.getString("kind") != ProviderKind.LM_STUDIO.name), localModelId = row.optString("localModelId"), preferredModel = row.optString("preferredModel")).also {
                require(validId(it.id) && it.id.startsWith("custom_") && it.title.length in 1..60)
                require(it.preferredModel.length <= 160 && it.preferredModel == it.preferredModel.trim() && it.preferredModel.none(Char::isISOControl))
                require(it.kind !in setOf(ProviderKind.LOCAL, ProviderKind.LUMO) || it.preferredModel.isEmpty())
                if (it.kind == ProviderKind.LOCAL) require(UUID.fromString(it.localModelId).toString() == it.localModelId && it.endpoint.isEmpty())
                else { require(it.model.length in 1..160); endpoint(it.kind, it.endpoint) }
            }
        }
        require(result.map { it.id }.distinct().size == result.size)
        return result
    }
    private fun write(context: Context, records: List<ProviderRecord>) {
        val json = JSONObject().put("version", 1).put("providers", JSONArray().apply { records.forEach { record ->
            put(JSONObject().put("id", record.id).put("title", record.title).put("kind", record.kind.name).put("model", record.model).put("endpoint", record.endpoint).put("vision", record.vision).put("localModelId", record.localModelId).put("preferredModel", record.preferredModel))
        } }).toString().toByteArray(Charsets.UTF_8)
        if (json.size > 512 * 1024) throw IOException("Provider settings have reached their storage limit. Remove an unused connection first.")
        val target = AtomicFile(file(context)); val output = target.startWrite()
        try { output.write(json); target.finishWrite(output) } catch (failure: Throwable) { target.failWrite(output); throw failure }
    }
}

internal interface ProviderSecretStore {
    fun write(context: Context, id: String, secret: String)
    fun read(context: Context, id: String): String?
    fun delete(context: Context, id: String)
}

/** Keys are private app data encrypted with a non-exportable Android Keystore key. */
internal object EncryptedProviderSecrets : ProviderSecretStore {
    private const val ALIAS = "cts.provider.credentials.v1"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    private fun file(context: Context, id: String): AtomicFile {
        require(ProviderRegistry.validId(id)); val folder = File(context.noBackupFilesDir, "provider-secrets")
        if (!folder.exists() && !folder.mkdirs()) throw IOException("Credential storage is unavailable.")
        return AtomicFile(File(folder, "$id.key"))
    }
    @Synchronized override fun write(context: Context, id: String, secret: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()); updateAAD(id.toByteArray()) }
        val data = JSONObject().put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP)).put("value", Base64.encodeToString(cipher.doFinal(secret.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)).toString()
        val target = file(context, id); val output = target.startWrite()
        try { output.write(data.toByteArray()); target.finishWrite(output) } catch (failure: Throwable) { target.failWrite(output); throw failure }
    }
    @Synchronized override fun read(context: Context, id: String): String? {
        val target = file(context, id)
        if (!target.baseFile.exists() && !File(target.baseFile.path + ".bak").exists()) return null
        val data = JSONObject(target.openRead().use { input ->
            val bytes = java.io.ByteArrayOutputStream(); val buffer = ByteArray(4096)
            while (true) {
                val count = input.read(buffer); if (count < 0) break
                if (bytes.size() + count > 32 * 1024) throw IOException("The saved credential is invalid.")
                bytes.write(buffer, 0, count)
            }
            bytes.toByteArray().toString(Charsets.UTF_8)
        })
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(data.getString("iv"), Base64.DEFAULT))); updateAAD(id.toByteArray()) }
        return cipher.doFinal(Base64.decode(data.getString("value"), Base64.DEFAULT)).toString(Charsets.UTF_8)
    }
    override fun delete(context: Context, id: String) = file(context, id).delete()
}
