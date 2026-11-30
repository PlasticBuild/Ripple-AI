package com.plasticbuild.ripple

import android.content.Context

/** One selected string owns every prepared destination; no bitmap, URL reuse across selections or hidden browser. */
internal class SelectedTextSearchSession(val text: String, private val quietContext: String? = null, val ghost: Boolean = false) : java.io.Closeable {
    init { require(SelectedTextSearch.valid(text)) }
    private val routes = linkedMapOf<String, String>()
    private val browserConfigurations = mutableMapOf<String, String>()
    private val nativeRoutes = mutableSetOf<String>()
    private var closed = false

    fun prepare(context: Context, engine: String, protectingUrl: String? = null, passive: Boolean = false): String? {
        // The capture policy uses Local AI as its safe fallback when every native tab is disabled.
        // Creating this unsent Ghost owner grants no model availability or online permission.
        if (closed || engine !in SearchSupport.destinations(context) && !(ghost && engine == "Local AI")) return null
        if (passive && !CaptureProviderRoutes.permitsPassive(engine)) return null
        if (!passive) routes.keys.filter { it != engine && CustomBrowserEngines.isId(it) }.forEach {
            routes.remove(it); browserConfigurations.remove(it)
        }
        val provider = CaptureProviderRoutes.nativeProvider(engine)
        if (ghost && provider !in setOf(ChatProvider.LOCAL, ChatProvider.LUMO)) return null
        val browserConfiguration = if (CustomBrowserEngines.isId(engine)) CustomBrowserEngines.configuration(engine) else null
        if (CustomBrowserEngines.isId(engine) && browserConfigurations[engine] != browserConfiguration) routes.remove(engine)
        routes[engine]?.let { cached ->
            val owner = LumoSupport.conversation(cached)
            if (provider == null || owner?.let { it.provider == provider && it.ghost == ghost } == true) return cached
            // The bounded native registry may have retired this prepared owner.
            // Recreate this selection under the current send policy, never reuse
            // its guest URL as a website or borrow another conversation.
            routes.remove(engine); nativeRoutes.remove(cached)
        }
        val url = when {
            ghost && provider !in setOf(ChatProvider.LOCAL, ChatProvider.LUMO) -> null
            provider != null -> LumoSupport.prepareCaptureNative(context, provider, text = text, quietContext = quietContext,
                ghost = ghost, protectingUrl = protectingUrl, passive = passive)
            else -> SearchSupport.prepareTextRoute(context, engine, text, quietContext)
        }
        if (url == null || url == LumoSupport.PENDING_ARCHIVE_URL) return url
        routes[engine] = url
        if (browserConfiguration != null) browserConfigurations[engine] = browserConfiguration
        if (provider != null) nativeRoutes += url
        return url
    }
    fun prepareEnabled(context: Context) {
        if (ghost) return
        // Duck is prepared on selection and must not displace one of the three
        // native conversations merely by preparing another tab.
        if (SearchPreloadSettings.enabled(context)) SearchSupport.destinations(context).filter(CaptureProviderRoutes::permitsPassive).forEach { prepare(context, it, passive = true) }
    }
    /** Prepare the same input before leaving Ripple; no unchosen conversation is started. */
    fun launchNativeGoogle(context: Context, explicitSend: Boolean = false): Boolean {
        if (ghost) return false
        if ((ChatRoutingSettings.localOnly(context) && !explicitSend) || prepare(context, "Google") == null) return false
        prepareEnabled(context)
        return SearchSupport.nativeGoogleText(context, text)
    }
    /** Update only Google's route after an explicit in-page text query; other tabs retain the selection. */
    internal fun replacePreparedGoogle(next: String) { if (!closed && !ghost && routes.containsKey("Google")) routes["Google"] = next }
    internal fun preparedEngines(): Set<String> = routes.keys.toSet()
    internal fun surroundingContext(): String? = quietContext
    /** A user-started fresh chat replaces only this exact cached native owner. */
    internal fun replacePreparedChat(engine: String, previous: String, next: String, retainedDraft: String = ""): Boolean {
        if (closed || routes[engine] != previous || previous !in nativeRoutes) return false
        val provider = CaptureProviderRoutes.nativeProvider(engine) ?: return false
        val owner = LumoSupport.conversation(next) ?: return false
        if (owner.provider != provider || owner.ghost != ghost || owner.submitted != 0 || owner.busy ||
            owner.messages.isNotEmpty() || owner.stagedAttachments.isNotEmpty() || owner.draft != retainedDraft) return false
        routes[engine] = next
        nativeRoutes.remove(previous); nativeRoutes += next
        return true
    }
    override fun close() {
        if (closed) return
        closed = true
        nativeRoutes.forEach(LumoSupport::closeSearchConversation)
        nativeRoutes.clear(); routes.clear(); browserConfigurations.clear()
    }
}
