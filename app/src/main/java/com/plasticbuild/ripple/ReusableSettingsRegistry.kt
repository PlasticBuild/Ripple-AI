package com.plasticbuild.ripple

import android.content.Context
import com.plasticbuild.ripple.data.SnapshotStore
import com.plasticbuild.ripple.ReusableSettingsProfile.Address
import com.plasticbuild.ripple.ReusableSettingsProfile.Spec
import com.plasticbuild.ripple.data.OverlayConfig
import com.plasticbuild.ripple.data.OverlayConfigCodec
import com.plasticbuild.ripple.data.ActionType
import com.plasticbuild.ripple.data.OverlayConfigurationManager
import org.json.JSONObject

/** Explicit reusable keys only. No runtime counters, account/profile IDs or preference-file dump. */
internal object ReusableSettingsRegistry {
    private val excluded = setOf("complete", "eligible", "privacy_accepted", "image_generation_revision",
        "launcher_icon_choice", "ocr_note_dismissed", "assistant_tts_engine", "assistant_tts_voice", CustomBrowserEngines.KEY)
    private val builtinProviders = setOf("local", "lumo", "ask_brave", "google_ai", "duck_ai")
    private val literalDefaults: Map<Address, Any> = mapOf(
            Address("app_prefs", "bubble_enabled") to false, // SettingsSession.java:13
            Address("circle_custom", "ai_location_without_asking") to false, // maps/AiLocationSettings.kt:13
            Address("circle_custom", "app_update_automatic_checks") to true, // AppUpdates.automaticChecks
            Address("circle_custom", "assistant_ask_online_help") to true, // AssistantHelpSettings.kt:23
            Address("circle_custom", "assistant_local_helper") to false, // AssistantHelpSettings.kt:19
            Address("circle_custom", "assistant_local_utilities_enabled") to false, // LocalUtilitySettings.kt:29
            Address("circle_custom", "assistant_online_conversion_fallback") to false, // ConversionFallbackSettings.kt:20
            Address("circle_custom", "assistant_online_helper") to false, // AssistantHelpSettings.kt:20
            Address("circle_custom", "assistant_prefer_private_sources") to true, // OnlineSourceSettings.kt:23
            Address("circle_custom", "browser_automatic_adblock_retry") to true, // BrowserPrivacySettings.kt:21
            Address("circle_custom", "browser_block_ads_trackers") to true, // BrowserPrivacySettings.kt:17
            Address("circle_custom", "browser_first_party_cookies") to false, // BrowserPrivacySettings.kt:19
            Address("circle_custom", "capture_manual_tool_controls_v1") to false, // CaptureToolPreferences.kt:13
            Address("circle_custom", "chat_background_responses") to true, // BackgroundResponseSettings.kt:7
            Address("circle_custom", "chat_local_only") to false, // ChatRoutingSettings.kt:20
            Address("circle_custom", "chat_history_categorized") to false, // ChatHistoryPresentation.categorized
            Address("circle_custom", "cts_backdrop_blur_dp") to 0, // AppearancePreferences.kt:40
            Address("circle_custom", "cts_capture_ripple") to true, // OverlayHazePreferences.kt:46
            Address("circle_custom", "cts_material_you") to true, // AppearancePreferences.kt:55
            Address("circle_custom", "cts_oled_black") to true, // AppearancePreferences.kt:64
            Address("circle_custom", "default_browser_links") to false, // BrowserLinks.java:10
            Address("circle_custom", "dev_jj_tip_venmo") to false, // FunModePreferences.kt:11
            Address("circle_custom", "developer_options_unlocked") to false, // DeveloperOptions.kt:11
            Address("circle_custom", "enhanced_thinking_display") to false, // EnhancedThinkingPreferences.kt:12
            Address("circle_custom", "experimental_heterogeneous_automatic") to false, // LocalHeterogeneousPreferences saved choice
            Address("circle_custom", "keep_ghost_mode_on") to false, // GhostPreferences.kt:19
            Address("circle_custom", "local_automatic_tasking") to true, // LocalAutomaticTaskingPreferences.kt:10
            Address("circle_custom", "local_answer_streaming") to true, // LocalAnswerStreaming.enabled
            Address("circle_custom", "local_multi_request_plans") to true, // MultiRequestPlanPreferences.enabled
            Address("circle_custom", "build58_local_scenarios_enabled") to false, // LocalScenarioSettings.enabled
            Address("circle_custom", "build58_local_scenarios_thorough") to false, // LocalScenarioSettings.thorough
            Address("circle_custom", "local_object_detection") to true, // ObjectDetectionSettings.kt:20
            Address("circle_custom", "lumo_background_enabled") to false, // LumoBackgroundSettings.kt:23
            Address("circle_custom", "online_block_known_telemetry") to true, // OnlinePrivacySettings.kt:16
            Address("circle_custom", "online_edit_compatibility_prompt") to false, // MessageEditSettings.kt:22
            Address("circle_custom", "phone_assistant_phone_actions") to true, // AssistantPreferences.kt:22
            Address("circle_custom", "phone_assistant_speak_replies") to true, // AssistantPreferences.kt:21
            Address("circle_custom", "phone_assistant_voice_on_launch") to true, // AssistantPreferences.kt:20
            Address("circle_custom", "prepare_other_search_engines") to false, // SearchPreloadSettings.kt:16
            Address("circle_custom", "show_home_navigation_labels") to false, // FirstRunSetupPreferences.kt:124
            Address("circle_custom", "show_local_model") to false, // LocalModelDisplayPreferences.kt:12
            Address("circle_custom", "show_npu_compute") to false, // LocalInferencePreferences.kt:58
            Address("circle_custom", "show_optional_local_models") to false, // OptionalModelSettings.kt:18
            Address("circle_custom", "show_vulkan_compute") to false, // LocalInferencePreferences.kt:51
            Address("circle_custom", "vibration_strength_percent") to 100, // FeedbackHaptics.java:19
            Address("circle_custom", "wake_word_foreground") to false, // WakeWordPreferences.foreground
            Address("circle_custom", "wake_word_background") to false, // WakeWordPreferences.background
            Address("ui_prefs", "use_google_lens_only") to false, // utils/UIPreferences.kt:18
    )
    val intentionalExclusions = listOf(
        "accounts, credentials, browser sessions/cookies and provider connection IDs",
        "chat, memory and snapshot contents; workspace names, IDs and selection",
        "downloaded/installed model state, measured benchmark winners and runtime residency",
        "Android permissions/roles, device TTS voice IDs, launcher component state and file/folder URIs",
        "diagnostic recording, job cursors, consent/first-run markers and selected external packages",
        "overlay custom labels and per-app gesture targets; layout and built-in gestures are reusable",
        "custom updater repositories and source-pattern feed URLs; no private endpoint is published",
        "SearXNG server addresses, enablement and connection-verification state",
        "custom search website names, URLs, IDs and enablement; these stay in personal settings backups",
    )

    private fun safeOverlay(raw: String): String {
        require(JSONObject(raw).getJSONArray("segments").length() in 1..64) { "Invalid reusable overlay layout" }
        val config = OverlayConfigCodec.decode(raw)
        return OverlayConfigCodec.encode(config.copy(activeSegmentIndex = -1, segments = config.segments.map { segment ->
            segment.copy(customName = null, gestureData = mutableMapOf(),
                gestures = segment.gestures.mapValues { if (it.value == ActionType.OPEN_APP) ActionType.NONE else it.value }.toMutableMap())
        }))
    }

    val specs: List<Spec> = buildList {
        val rows = linkedMapOf<Address, Spec>()
        fun add(store: String, key: String, type: String, effective: (suspend (Context) -> Any?)? = null,
            optional: Boolean = false, valid: (Any) -> Boolean = { true }, normalize: (Any) -> Any = { it }, preferEffective: Boolean = false,
            privateValue: (Any) -> Boolean = { false }) {
            rows[Address(store, key)] = Spec(Address(store, key), type, effective, valid, optional, normalize, preferEffective, privateValue)
        }
        fun custom(key: String, type: String, effective: (suspend (Context) -> Any?)? = null,
            optional: Boolean = false, valid: (Any) -> Boolean = { true }, preferEffective: Boolean = false,
            privateValue: (Any) -> Boolean = { false }) = add("circle_custom", key, type, effective, optional, valid, preferEffective = preferEffective, privateValue = privateValue)
        val stores = mapOf("selected_lang" to "OcrSettings", "search_engine_order" to "ui_prefs",
            "use_google_lens_only" to "ui_prefs", "bubble_enabled" to "app_prefs")
        // Existing portable keys remain an explicit allowlist. Nullable custom prompts and
        // preferred overrides preserve absence instead of materializing a different policy.
        for ((key, type) in PortableSettingsKeys.types) {
            if (key in excluded) continue
            val address = Address(stores[key] ?: "circle_custom", key)
            val fallback = literalDefaults[address]
            val effective: (suspend (Context) -> Any?)? = if (fallback == null) null else { _: Context -> fallback }
            add(address.store, key, type, effective,
                optional = fallback == null && type == "String")
        }
        for ((address, value) in literalDefaults) {
            val type = when (value) { is Boolean -> "Boolean"; is Int -> "Int"; is Long -> "Long"; is Float -> "Float"; else -> error("Invalid reviewed default") }
            add(address.store, address.key, type, { value })
        }
        custom(SearchPreloadSettings.MODE_KEY, "String", { SearchPreloadSettings.mode(it).key },
            valid = { value -> SearchPreloadMode.entries.any { it.key == value } })
        custom("chat_auto_follow", "Boolean", { ChatAutoFollowPreferences.enabled(it) })
        custom("app_update_repository", "String", { AppUpdateRepository.DEFAULT.slug },
            valid = { it == AppUpdateRepository.DEFAULT.slug }, privateValue = { it != AppUpdateRepository.DEFAULT.slug })
        custom("cts_interface_animations", "Boolean", { InterfaceAnimations.enabled(it) })
        custom("chat_top_fade_dp", "Int", { ChatTopFade.extent(it) }, valid = { it is Int && it in 0..200 })
        custom("overlay_long_press_delay_ms", "Int", { OverlayLaunchDelay.read(it) }, valid = { it is Int && it in 200..2000 })
        custom("cts_chat_background_motion", "Boolean", { HomeMotionSettings.chatBackgroundEnabled(it) })
        custom("cts_curved_home_pager", "Boolean", { HomeMotionSettings.curvedPagerEnabled(it) })
        custom("cts_interface_theme", "String", { InterfaceTheme.current(it).id }, valid = { value -> ThemeStyle.entries.any { it.id == value } })
        custom("cts_appearance_mode", "String", { AppearancePreferences.mode(it).id }, valid = { value -> AppearanceMode.entries.any { it.id == value } })
        custom("cts_app_font", "String", { AppearancePreferences.font(it).id }, valid = { value -> AppFont.entries.any { it.id == value } })
        custom("cts_custom_accent", "Int", { AppearancePreferences.customAccent(it) })
        custom("cts_backdrop_blur_dp", "Int", { AppearancePreferences.blurDp(it) }, valid = { it is Int && it in 0..32 })
        custom("local_reply_character_limit", "Int", { LocalReplyLimitPreferences.limit(it) }, valid = { it is Int && it in 50..8000 })
        custom("local_reply_thinking_mode", "Boolean", { LocalReplyLimitPreferences.capture(it).thinking })
        custom("local_object_detection_profile", "String", { ObjectDetectionSettings.profile(it).id },
            valid = { value -> ObjectDetectionSettings.Profile.entries.any { it.id == value } })
        custom("phone_assistant_search_target", "String", { AssistantPreferences.searchTarget(it) },
            valid = { it is String && AssistantPreferences.searchService(it) != null })
        add("circle_custom", "pdf_ocr_engine", "String", { PdfOcrSettings.Engine.TESSERACT.id },
            valid = { value -> PdfOcrSettings.choices.any { it.id == value } },
            normalize = { if (it == PdfOcrSettings.Engine.SCREEN_FAST.id) PdfOcrSettings.Engine.SCREEN_BALANCED.id else it })
        custom("online_media_ask_every_time", "Boolean", { OnlineMediaSettings.askEveryTime(it) })
        custom("online_media_mode", "String", { OnlineMediaSettings.mode(it).key }, valid = { value -> OnlineMediaMode.entries.any { it.key == value } })
        custom("snapshot_copy_text_automatic_save", "Boolean", { ScreenImageSavePreferences.copyTextAutomatic(it) })
        custom("translated_screen_automatic_save", "Boolean", { ScreenImageSavePreferences.translatedAutomatic(it) })
        custom("snapshot_save_destination", "String", { ScreenImageSavePreferences.snapshotDestination(it).id }, valid = { value -> ScreenImageSaveDestination.entries.any { it.id == value } })
        custom("translated_screen_save_destination", "String", { ScreenImageSavePreferences.translatedDestination(it).id }, valid = { value -> ScreenImageSaveDestination.entries.any { it.id == value } })
        custom("snapshot_retention_days", "Int", { SnapshotStore.retentionDays(it) }, valid = { it is Int && RetentionChoices.validDays(it) })
        custom("snapshot_history_enabled", "Boolean", { SnapshotStore.enabled(it) })
        custom("snapshot_analysis_enabled", "Boolean", { SnapshotAnalysisEngine.enabled(it) })
        custom("chat_history_saving", "Boolean", { ChatHistoryStore.savingEnabled(it) })
        custom("lumo_history_days", "Int", { ChatHistoryStore.retentionDays(it) }, valid = { it is Int && RetentionChoices.validDays(it) })
        custom("chat_history_optimizer", "Boolean", { ChatHistoryOptimizer.enabled(it) })
        custom("user_memory_enabled", "Boolean", { UserMemoryStore.enabled(it) })
        custom("workspaces_enabled", "Boolean", { WorkspaceStore.enabled(it) })
        custom("user_memory_auto", "Boolean", { true }) // UserMemoryStore.autoLearn's saved preference, not current provider eligibility.
        // Virtual default policy only. Root's new-document hook reads this; existing memory
        // documents are never rewritten/merged by seeding a settings profile.
        custom("public_default_user_memory_unified", "Boolean", { UserMemoryStore.unifiedPreference(it) })
        custom("rust_inference_backend", "String", { RustInferenceWorkerBackend.AUTOMATIC.name },
            valid = { value -> RustInferenceWorkerBackend.entries.any { it.name == value } })
        custom("npu_provider", "String", { LocalNpuProvider.GENIEX.name },
            valid = { value -> LocalNpuProvider.entries.any { it.name == value && it != LocalNpuProvider.LITERT_LM } })
        custom("local_ai_automatic_model", "Boolean", { context ->
            val selected = context.getSharedPreferences("circle_custom", 0).all["local_ai_model_profile"] as? String
            LocalModelCatalog.migratedSelection(selected) == null
        })
        custom("local_ai_model_profile", "String", optional = true, valid = { value -> LocalModelCatalog.profiles.any { it.id == value } })
        custom("local_ai_fusion", "Boolean", { LocalFusion.enabled(it) })
        custom("local_ai_fusion_preferred_profile", "String", optional = true, valid = { value -> LocalModelCatalog.profiles.any { it.id == value } })
        add("circle_custom", "ocr_performance_profile", "String", { OcrProfiles.AUTO },
            valid = { it is String && it in setOf("auto", "balanced", "quality") },
            normalize = { if (it == OcrProfiles.FAST) OcrProfiles.AUTO else it })
        add("OcrSettings", "selected_lang", "String", { "eng" }, valid = { it is String && it.matches(Regex("[A-Za-z0-9_+-]{1,80}")) })
        custom("rambler_mode", "String", { RamblerPreferences.capture(it).storageValue }, valid = { value -> RamblerMode.entries.any { it.storageValue == value } })
        custom("dev_fun_mode_v1", "String", { FunModePreferences.capture(it).id })
        custom("lumo_api_model", "String", { LumoModelSettings.selected(it).id }, valid = { value -> LumoModel.entries.any { it.id == value } })
        custom("duck_ai_model", "String", { DuckAiSettings.model(it) },
            valid = { value -> DuckAiWebsiteContract.models.any { it.id == value } })
        custom("lumo_preferred_model", "String", optional = true, valid = { value -> LumoModel.entries.any { it.id == value } })
        custom("lumo_background_mode", "String", { LumoBackgroundSettings.options(it).mode.name }, valid = { value -> LumoBackgroundMode.entries.any { it.name == value } })
        custom("home_chat_provider", "String", { LocalAiPreferences.selectedProvider(it) }, valid = { it is String && it in builtinProviders }, privateValue = { it is String && it !in builtinProviders })
        custom("assistant_online_helper_provider", "String", { "lumo" }, valid = { it is String && it in builtinProviders }, privateValue = { it is String && it !in builtinProviders })
        custom("image_generation_provider", "String", { "lumo" }, valid = { it is String && it in builtinProviders }, privateValue = { it is String && it !in builtinProviders })
        custom("image_generation_model", "String", { "" })
        custom("lumo_prompt", "String", { LumoPromptSettings.get(it) },
            valid = { it is String && it.isNotBlank() && it.length <= LumoPromptSettings.MAX_LENGTH })
        custom("local_ai_visual_prompt", "String", { LocalAiPromptSettings.get(it) },
            valid = { it is String && it.isNotBlank() && it.length <= LocalAiPromptSettings.MAX_LENGTH })
        custom("brave_website_tool_prompt_v1", "String", { BraveWebsitePromptSettings.get(it) },
            valid = { it is String && BraveWebsitePromptSettings.valid(it) })
        custom("automatic_tasking_ai", "String", { "fast" },
            valid = { it == "fast" || it is String && it.startsWith("provider:") && it.removePrefix("provider:") in builtinProviders - "local" },
            privateValue = { it is String && it.startsWith("provider:") && it.removePrefix("provider:") !in builtinProviders })
        custom("screen_background_provider", "String", { LumoBackgroundSettings.options(it).providerId }, valid = { it is String && it in builtinProviders }, privateValue = { it is String && it !in builtinProviders })
        custom("screen_online_provider", "String", { ProcessingSettings.onlineProvider(it).key }, valid = { it is String && it in builtinProviders }, privateValue = { it is String && it !in builtinProviders })
        custom("screen_local_ai_provider", "String", { ProcessingSettings.localAiProvider(it).key }, valid = { it is String && it in builtinProviders }, privateValue = { it is String && it !in builtinProviders })
        custom("processing_preference", "String", { ProcessingSettings.preferred(it).name }, valid = { value -> ProcessingMode.entries.any { it.name == value } })
        custom("translation_processing_preference", "String", { ProcessingSettings.translationPreferred(it).name }, valid = { value -> ProcessingMode.entries.any { it.name == value } })
        custom("assistant_tts_rate", "Float", { AssistantVoicePreferences.load(it).rate }, valid = { it is Float && it in .5f..2f })
        custom("assistant_tts_pitch", "Float", { AssistantVoicePreferences.load(it).pitch }, valid = { it is Float && it in .5f..2f })
        custom("assistant_source_order", "String", { OnlineSourceSettings.order(it).joinToString(",") { source -> source.name } }, preferEffective = true)
        custom(ResearchSettings.KEY, "String", { ResearchSettings.mode(it).name },
            valid = { value -> ResearchMode.entries.any { it.name == value } }, preferEffective = true)
        custom(ResearchSettings.FOCUS_KEY, "String", { ResearchSettings.filters(it).focus.name },
            valid = { value -> ResearchFocus.entries.any { it.name == value } }, preferEffective = true)
        custom(ResearchSettings.DATE_KEY, "String", { ResearchSettings.filters(it).dateWindow.name },
            valid = { value -> ResearchDateWindow.entries.any { it.name == value } }, preferEffective = true)
        custom(ResearchSettings.DOMAINS_KEY, "String", { ResearchSettings.filters(it).selectedDomains.joinToString(",") },
            valid = { it is String && ResearchFilterPolicy.parseDomains(it) != null }, preferEffective = true,
            privateValue = { it is String && it.isNotBlank() })
        custom("image_search_sources", "StringSet", { ImageSearchSettings.sources(it).map { source -> source.name }.toSet() },
            valid = { it is Set<*> && it.isNotEmpty() && it.all { name -> OnlineSource.active.any { source -> source.name == name } } }, preferEffective = true)
        custom("capture_action_order_v1", "String", { CaptureAction.entries.joinToString(",") { action -> action.id } },
            valid = { it is String && it.split(',').all { id -> CaptureAction.entries.any { action -> action.id == id } } })
        custom("capture_action_hidden_v1", "StringSet", { emptySet<String>() },
            valid = { it is Set<*> && it.all { id -> CaptureAction.entries.any { action -> action.id == id } } })
        add("ui_prefs", "search_engine_order", "String", { EngineSupport.orderedNames(it).filter { name -> name in EngineSupport.NAMES }.joinToString(",") },
            valid = { it is String && it.split(',').all { name -> name in EngineSupport.NAMES || name == AskBraveBrowser.LEGACY_NAME } }, preferEffective = true)
        custom("vibration_activation", "Boolean", { FeedbackHaptics.activationEnabled(it) })
        custom("vibration_toolbar", "Boolean", { FeedbackHaptics.toolbarEnabled(it) })
        custom("vibration_drawing_start", "Boolean", { FeedbackHaptics.drawingEnabled(it) })
        custom("vibration_activation_strength_percent", "Int", { FeedbackHaptics.activationStrengthPercent(it) }, valid = { it is Int && it in 0..100 })
        custom("vibration_toolbar_strength_percent", "Int", { FeedbackHaptics.toolbarStrengthPercent(it) }, valid = { it is Int && it in 0..100 })
        custom("vibration_drawing_strength_percent", "Int", { FeedbackHaptics.drawingStrengthPercent(it) }, valid = { it is Int && it in 0..100 })
        custom("cts_capture_ripple_ms", "Int", { OverlayHazePreferences.speedMillis(it) }, valid = { it is Int && it in 100..5000 })
        custom("overlay_edge_breathing_ms", "Int", { OverlayHazePreferences.breathingMillis(it) }, valid = { it is Int && it in 1000..20000 })
        custom("overlay_effect_custom_accent", "Int", { OverlayHazePreferences.customEffectAccent(it) })
        custom("overlay_edge_intensity", "Int", { OverlayHazePreferences.edgeIntensity(it) }, valid = { it is Int && it in 0..200 })
        custom("overlay_ripple_intensity", "Int", { OverlayHazePreferences.rippleIntensity(it) }, valid = { it is Int && it in 0..200 })
        custom("cts_edge_lighting", "Boolean", { OverlayHazePreferences.ctsEdgeLighting(it) })
        custom("assistant_capture_ripple", "Boolean", { OverlayHazePreferences.assistantRipple(it) })
        custom("assistant_edge_lighting", "Boolean", { OverlayHazePreferences.assistantEdgeLighting(it) })
        custom("overlay_effect_follow_app_colors", "Boolean", { OverlayHazePreferences.followAppColors(it) })
        custom("overlay_edge_breathing", "Boolean", { OverlayHazePreferences.edgeBreathing(it) })
        custom("dev_memory_manual_idle_release", "Boolean", { MemoryCleanerExperiments.manualIdleReleaseEnabled(it) })
        custom("dev_memory_selected_apps", "Boolean", { MemoryCleanerExperiments.selectedAppsEnabled(it) })
        custom("dev_memory_samsung_shortcut", "Boolean", { MemoryCleanerExperiments.samsungShortcutEnabled(it) })
        custom("local_ai_prepare_ram", "Boolean", { LocalAiRamPreparation.enabled(it) })
        for (source in OnlineSource.active.filterNot { it == OnlineSource.SEARXNG })
            custom(source.key, "Boolean", { OnlineSourceSettings.enabled(it, source) })
        for (name in EngineSupport.NAMES) {
            val legacy = if (name == AskBraveBrowser.NAME) AskBraveBrowser.LEGACY_NAME else name
            custom("engine_enabled_$legacy", "Boolean", { EngineSupport.enabled(it, name) })
        }
        for (id in builtinProviders) {
            val copy = when (id) { "local" -> "local_ai_copy_enabled"; "lumo" -> "lumo_copy_enabled"; else -> "provider_copy_$id" }
            val translate = when (id) { "local" -> "local_ai_translate_enabled"; "lumo" -> "lumo_translate_enabled"; else -> "provider_translate_$id" }
            custom(copy, "Boolean", { ProviderPolicy.copyTextEnabled(it, id) })
            custom(translate, "Boolean", { ProviderPolicy.translateEnabled(it, id) })
            custom("provider_history_days_$id", "Int", { -1 }, valid = { it is Int && (it == -1 || RetentionChoices.validDays(it)) })
            custom("provider_history_enabled_$id", "Boolean", optional = true) // Missing deliberately inherits shared history.
            custom("user_memory_learn_$id", "Boolean", { UserMemoryStore.learningPreference(it, ChatProvider.fromKey(id)) })
            custom("user_memory_share_$id", "Boolean", { UserMemoryStore.sharesWith(it, ChatProvider.fromKey(id)) })
            custom("user_memory_days_$id", "Int", { 30 }, valid = { it is Int && RetentionChoices.validDays(it) })
            custom("user_memory_retention_enabled_$id", "Boolean", { true })
        }
        add("overlay_prefs", "overlay_config", "String", { context ->
            OverlayConfigCodec.encode(OverlayConfig(segments = listOf(OverlayConfigurationManager(context).newSegment())))
        },
            valid = { it is String && runCatching {
                // Property order can differ between release and host Gson reflection.
                // Structural equality still rejects fields removed by sanitization.
                com.google.gson.JsonParser.parseString(safeOverlay(it)) == com.google.gson.JsonParser.parseString(it)
            }.getOrDefault(false) },
            normalize = { safeOverlay(it as String) })
        addAll(rows.values.sortedWith(compareBy<Spec> { it.address.store }.thenBy { it.address.key }))
    }
}
