package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException

/** Image generation selects a recipient and exact image model independently of ordinary chat. */
internal object ImageGenerationSettings {
    private const val PROVIDER = "image_generation_provider"
    private const val MODEL = "image_generation_model"
    private const val REVISION = "image_generation_revision"
    val keys = setOf(PROVIDER, MODEL, REVISION)
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    data class Selection(val providerId: String = "lumo", val model: String = "")
    data class Target(val record: ProviderRecord, val model: String)
    private fun prefs(context: Context) = context.getSharedPreferences("circle_custom", 0)
    fun visible(records: List<ProviderRecord>, selection: Selection = Selection()) =
        selection.providerId.startsWith("custom_") || records.any { it.id.startsWith("custom_") && it.kind !in setOf(ProviderKind.LOCAL, ProviderKind.LUMO) }
    fun compatible(record: ProviderRecord) = record.enabled && record.id.startsWith("custom_") &&
        record.kind in setOf(ProviderKind.OPENAI, ProviderKind.GEMINI, ProviderKind.GROK, ProviderKind.OPENAI_COMPATIBLE)
    fun candidates(records: List<ProviderRecord>) = listOf(ProviderRecord("lumo", "Lumo", ProviderKind.LUMO)) + records.filter(::compatible)
    fun selection(context: Context) = Selection(prefs(context).getString(PROVIDER, "lumo").orEmpty(), prefs(context).getString(MODEL, "").orEmpty())
    fun provider(context: Context) = ChatProvider.fromKey(selection(context).providerId)
    fun fingerprint(context: Context) = selection(context).let { "${it.providerId}|${it.model}|${prefs(context).getLong(REVISION, 0)}" }
    internal fun validModel(kind: ProviderKind, model: String): Boolean = model.length in 1..160 && model == model.trim() &&
        model.none { it.isISOControl() || it.isWhitespace() } &&
        (if (kind == ProviderKind.GEMINI) model.removePrefix("models/").matches(Regex("[A-Za-z0-9._-]+"))
        else model.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:/@+-]{0,159}")) && !model.contains("://"))

    @Synchronized fun set(context: Context, providerId: String, model: String, records: List<ProviderRecord> = ProviderRegistry.records.value) {
        require(providerId == "lumo" || records.any { it.id == providerId && compatible(it) }) { "Choose an available image API connection." }
        val exact = if (providerId == "lumo") "" else model.trim()
        val record = records.firstOrNull { it.id == providerId }
        require(providerId == "lumo" || record != null && validModel(record.kind, exact)) { "Enter the exact image-generation model ID from your provider." }
        val settings = prefs(context)
        if (selection(context) == Selection(providerId, exact)) return
        settings.edit().putString(PROVIDER, providerId).putString(MODEL, exact)
            .putLong(REVISION, settings.getLong(REVISION, 0) + 1).apply()
        changes.value += 1
    }

    suspend fun resolve(context: Context): Target {
        val selected = selection(context)
        val record = ProviderRegistry.resolve(context, selected.providerId)
            ?: throw IOException("The selected image connection was removed. Choose Lumo or another image provider in Settings → AI tools → Online image generation.")
        if (record.id == "lumo") return Target(record, "")
        if (!compatible(record)) throw IOException("The selected connection does not support this image-generation API. Choose another image provider in Settings.")
        if (!validModel(record.kind, selected.model)) throw IOException("Set an exact image-generation model ID in Settings before generating an image.")
        ProviderRegistry.endpoint(record.kind, record.endpoint)
        return Target(record, selected.model)
    }
}
