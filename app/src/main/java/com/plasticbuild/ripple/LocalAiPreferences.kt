package com.plasticbuild.ripple

import android.content.Context

object LocalAiPreferences {
    private const val KEY = "home_chat_provider"
    @JvmStatic fun selectedProvider(context: Context): String =
        context.getSharedPreferences("circle_custom", 0).getString(KEY, "lumo")
            .takeIf { it != null && ProviderRegistry.validId(it) } ?: "lumo"
    @JvmStatic fun setSelectedProvider(context: Context, provider: String) {
        require(ProviderRegistry.validId(provider)) { "Invalid chat provider" }
        context.getSharedPreferences("circle_custom", 0).edit().putString(KEY, provider).apply()
    }
    @JvmStatic fun provider(context: Context): ChatProvider = ChatProvider.fromKey(selectedProvider(context))
    @JvmStatic fun setProvider(context: Context, provider: ChatProvider) = setSelectedProvider(context, provider.key)
}
