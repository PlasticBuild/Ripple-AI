package com.plasticbuild.ripple

import com.plasticbuild.ripple.data.SearchEngine
import java.io.IOException

/** Stable connection identity shared by capture pickers, handoffs and native owners. */
object CaptureProviderRoutes {
    @JvmStatic fun isCustomId(id: String): Boolean = id.startsWith("custom_") && ProviderRegistry.validId(id)
    @JvmStatic fun customIds(): List<String> = ProviderRegistry.records.value.filter { isCustomId(it.id) }.map { it.id }
    @JvmStatic fun customEnabled(id: String): Boolean = ProviderRegistry.records.value.any { it.id == id && isCustomId(id) && it.enabled }
    @JvmStatic fun label(id: String): String = ProviderRegistry.records.value.firstOrNull { it.id == id }?.title ?: "Unavailable provider"

    /** Google capture has its own browser owner; main/Assistant Google owners are mapped on return only. */
    @JvmStatic fun nativeProvider(name: String): ChatProvider? = when (val engine = SearchEngine.fromName(name)) {
        SearchEngine.LocalAI -> ChatProvider.LOCAL
        SearchEngine.Lumo -> ChatProvider.LUMO
        SearchEngine.AskBrave -> ChatProvider.BRAVE
        SearchEngine.DuckAi -> ChatProvider.DUCK
        is SearchEngine.Custom -> ChatProvider.fromKey(engine.providerId)
        else -> null
    }

    fun engine(provider: ChatProvider): SearchEngine = when (provider) {
        ChatProvider.LOCAL -> SearchEngine.LocalAI
        ChatProvider.LUMO -> SearchEngine.Lumo
        ChatProvider.BRAVE -> SearchEngine.AskBrave
        ChatProvider.GOOGLE -> SearchEngine.Google
        ChatProvider.DUCK -> SearchEngine.DuckAi
        else -> {
            require(isCustomId(provider.key)) { "This provider has no screen-search route." }
            SearchEngine.Custom(provider.key)
        }
    }

    internal fun requireAvailable(provider: ChatProvider) {
        val record = ProviderRegistry.records.value.firstOrNull { it.id == provider.key }
            ?: throw IOException("This provider connection was removed. Your selection and chat are kept; choose another agent.")
        if (!record.enabled) throw IOException("This provider is disabled. Your selection and chat are kept.")
    }

    @JvmStatic fun permitsPassive(name: String): Boolean = !isCustomId(name) && !CustomBrowserEngines.isId(name) && name != "Duck.ai"
    @JvmStatic fun ownsNative(name: String, url: String): Boolean = LumoSupport.conversation(url)?.let {
        engine(it.provider).name == name
    } == true
}
