package com.plasticbuild.ripple

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter

/** Immutable display evidence from the dispatch that produced a reply. Never routing authority. */
internal data class ReplySource(
    val providerId: String,
    val providerTitle: String,
    val modelId: String? = null,
    val modelTitle: String? = null,
) {
    fun valid(): Boolean = ProviderRegistry.validId(providerId) && displayValue(providerTitle) &&
        (modelId == null || displayValue(modelId)) && (modelTitle == null || displayValue(modelTitle)) &&
        (modelId == null) == (modelTitle == null)

    private val displayProviderTitle: String get() = if (providerId == "ask_brave" &&
        providerTitle == AskBraveBrowser.LEGACY_NAME) AskBraveBrowser.NAME else providerTitle

    val label: String get() = when {
        !valid() -> UNKNOWN_LABEL
        modelTitle == null -> displayProviderTitle
        modelTitle == displayProviderTitle || modelTitle.startsWith("$displayProviderTitle ") -> modelTitle
        else -> "$displayProviderTitle · $modelTitle"
    }

    companion object {
        const val UNKNOWN_LABEL = "Assistant"
        val RIPPLE = ReplySource("ripple", "Ripple")
        val BRAVE = ReplySource("ask_brave", AskBraveBrowser.NAME)
        private fun displayValue(value: String) = value.isNotBlank() && value == value.trim() &&
            value.length <= 160 && value.none(Char::isISOControl)

        fun provider(provider: ChatProvider) = ReplySource(provider.key, provider.title)
        fun online(record: ProviderRecord) = ReplySource(record.id, record.title,
            record.effectiveModel.takeIf { it.isNotBlank() }, record.effectiveModel.takeIf { it.isNotBlank() })
        fun lumo(model: LumoModel) = ReplySource("lumo", "Lumo", model.id, model.title)
        fun local(provider: ChatProvider, title: String, execution: LocalModelExecution) =
            ReplySource(provider.key, title, execution.variant,
                if (execution.name == "Imported model") execution.variant else execution.name)
                .also { require(execution.valid() && it.valid()) }
    }
}

/** Hidden helper/router identities never replace the actual primary answer's header.
 * Direct current-information answers and joined recovery explicitly adopt their helper. */
internal class ReplySourceSelection(private val publish: (ReplySource) -> Unit) {
    private var helper: ReplySource? = null
    fun capture(phase: AssistantHelpPhase, source: ReplySource) {
        require(source.valid())
        if (phase == AssistantHelpPhase.HELPER) helper = source
        else publish(source)
    }
    fun adoptDirectHelper() { helper?.let(publish) }
}

/** Optional additive metadata: old/unknown records remain readable without inventing a model. */
internal object ReplySourceCodec {
    fun write(writer: JsonWriter, source: ReplySource?) {
        if (source == null) { writer.nullValue(); return }
        require(source.valid())
        writer.beginObject().name("providerId").value(source.providerId)
            .name("providerTitle").value(source.providerTitle)
            .name("modelId").value(source.modelId).name("modelTitle").value(source.modelTitle).endObject()
    }
    fun read(reader: JsonReader): ReplySource? {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) { reader.skipValue(); return null }
        val values = mutableMapOf<String, String?>()
        reader.beginObject()
        while (reader.hasNext()) {
            val key = reader.nextName()
            if (key !in setOf("providerId", "providerTitle", "modelId", "modelTitle") ||
                reader.peek() !in setOf(JsonToken.STRING, JsonToken.NULL)) reader.skipValue()
            else values[key] = if (reader.peek() == JsonToken.NULL) { reader.nextNull(); null } else reader.nextString()
        }
        reader.endObject()
        return ReplySource(values["providerId"] ?: return null, values["providerTitle"] ?: return null,
            values["modelId"], values["modelTitle"]).takeIf(ReplySource::valid)
    }
}
