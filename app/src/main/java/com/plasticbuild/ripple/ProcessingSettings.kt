package com.plasticbuild.ripple

import android.content.Context
import android.content.res.ColorStateList
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.widget.*
import kotlinx.coroutines.*

enum class ProcessingMode(val title: String) { LOCAL("Local"), ONLINE("Lumo"), LOCAL_AI("Local AI"), BRAVE(AskBraveBrowser.NAME);
    val isOnline: Boolean get() = this == ONLINE || this == BRAVE
}

object ProcessingSettings {
    internal const val COPY_KEY = "lumo_copy_enabled"
    internal const val TRANSLATE_KEY = "lumo_translate_enabled"
    internal const val AI_COPY_KEY = "local_ai_copy_enabled"
    internal const val AI_TRANSLATE_KEY = "local_ai_translate_enabled"
    internal const val ONLINE_PROVIDER_KEY = "screen_online_provider"
    internal const val LOCAL_AI_PROVIDER_KEY = "screen_local_ai_provider"
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
    internal const val DEFAULT_KEY = "processing_preference"
    internal const val TRANSLATION_DEFAULT_KEY = "translation_processing_preference"
    private fun savedMode(context: Context, key: String): ProcessingMode {
        val id = try { prefs(context).getString(key, null) } catch (_: ClassCastException) { null }
        return ProcessingMode.entries.firstOrNull { it.name == id } ?: ProcessingMode.LOCAL
    }
    @JvmStatic fun preferred(context: Context) = savedMode(context, DEFAULT_KEY)
    @JvmStatic fun setPreferred(context: Context, mode: ProcessingMode) {
        prefs(context).edit().putString(DEFAULT_KEY, mode.name).apply()
    }
    @JvmStatic fun translationPreferred(context: Context): ProcessingMode {
        val settings = prefs(context)
        // A saved default is authoritative. The old Brave switch is read only
        // for installations that have never saved the canonical choice.
        if (settings.contains(TRANSLATION_DEFAULT_KEY)) return savedMode(context, TRANSLATION_DEFAULT_KEY)
        return if (runCatching { settings.getBoolean(BraveWebsiteSettings.TRANSLATION_KEY, false) }.getOrDefault(false))
            ProcessingMode.BRAVE else ProcessingMode.LOCAL
    }
    @JvmStatic fun setTranslationPreferred(context: Context, mode: ProcessingMode) {
        prefs(context).edit().putString(TRANSLATION_DEFAULT_KEY, mode.name)
            .remove(BraveWebsiteSettings.TRANSLATION_KEY).apply()
    }
    internal fun featureEnabled(context: Context, mode: ProcessingMode, translation: Boolean): Boolean = when (mode) {
        ProcessingMode.LOCAL -> true
        ProcessingMode.ONLINE -> if (translation) translationEnabled(context) else copyEnabled(context)
        ProcessingMode.LOCAL_AI -> if (translation) aiTranslationEnabled(context) else aiCopyEnabled(context)
        ProcessingMode.BRAVE -> if (translation) braveTranslationEnabled(context) else braveCopyEnabled(context)
    }
    /** Only an explicit enable confirmation may repair an existing feature opt-out.
     * This does not grant online consent, sharing permission or a Ghost exception. */
    internal fun applyDefault(context: Context, mode: ProcessingMode, translation: Boolean,
        enableFeature: Boolean = false): Boolean {
        if (!featureEnabled(context, mode, translation)) {
            if (!enableFeature) return false
            val id = when (mode) {
                ProcessingMode.ONLINE -> onlineProvider(context).key
                ProcessingMode.LOCAL_AI -> localAiProvider(context).key
                ProcessingMode.BRAVE -> "ask_brave"
                ProcessingMode.LOCAL -> error("Local OCR is always available")
            }
            if (translation) ProviderPolicy.setTranslateEnabled(context, id, true)
            else ProviderPolicy.setCopyTextEnabled(context, id, true)
        }
        if (translation) setTranslationPreferred(context, mode) else setPreferred(context, mode)
        return true
    }
    @JvmStatic fun onlineProvider(context: Context) = selected(context, ONLINE_PROVIDER_KEY, "lumo")
    @JvmStatic fun localAiProvider(context: Context) = selected(context, LOCAL_AI_PROVIDER_KEY, "local")
    private fun selected(context: Context, key: String, fallback: String): ChatProvider {
        val value = prefs(context).getString(key, null) ?: fallback
        return ChatProvider.fromKey(value.takeIf(ProviderRegistry::validId) ?: "unavailable_provider")
    }
    suspend fun setOnlineProvider(context: Context, provider: ChatProvider) = setProvider(context, provider, false)
    suspend fun setLocalAiProvider(context: Context, provider: ChatProvider) = setProvider(context, provider, true)
    private suspend fun setProvider(context: Context, provider: ChatProvider, local: Boolean) {
        val record = ProviderRegistry.resolve(context, provider.key) ?: throw java.io.IOException("This connection is no longer available.")
        require(record.enabled && record.vision && (record.kind == ProviderKind.LOCAL) == local) { "Choose an available vision-capable ${if (local) "local" else "online"} assistant." }
        prefs(context).edit().putString(if (local) LOCAL_AI_PROVIDER_KEY else ONLINE_PROVIDER_KEY, provider.key).apply()
    }
    @JvmStatic fun copyEnabled(context: Context) = ProviderPolicy.copyTextEnabled(context, onlineProvider(context).key)
    @JvmStatic fun translationEnabled(context: Context) = ProviderPolicy.translateEnabled(context, onlineProvider(context).key)
    @JvmStatic fun setCopyEnabled(context: Context, enabled: Boolean) = ProviderPolicy.setCopyTextEnabled(context, onlineProvider(context).key, enabled)
    @JvmStatic fun setTranslationEnabled(context: Context, enabled: Boolean) = ProviderPolicy.setTranslateEnabled(context, onlineProvider(context).key, enabled)
    @JvmStatic fun braveCopyEnabled(context: Context) = ProviderPolicy.copyTextEnabled(context, "ask_brave")
    @JvmStatic fun braveTranslationEnabled(context: Context) = ProviderPolicy.translateEnabled(context, "ask_brave")
    @JvmStatic fun aiCopyEnabled(context: Context) = ProviderPolicy.copyTextEnabled(context, localAiProvider(context).key)
    @JvmStatic fun aiTranslationEnabled(context: Context) = ProviderPolicy.translateEnabled(context, localAiProvider(context).key)
    @JvmStatic fun setAiCopyEnabled(context: Context, enabled: Boolean) = ProviderPolicy.setCopyTextEnabled(context, localAiProvider(context).key, enabled)
    @JvmStatic fun setAiTranslationEnabled(context: Context, enabled: Boolean) = ProviderPolicy.setTranslateEnabled(context, localAiProvider(context).key, enabled)
    /** Use the validated default internet route, including cellular and VPN. Captive portals stay local. */
    @JvmStatic fun internetReady(context: Context): Boolean {
        val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return false
        return try { internetReady(manager.getNetworkCapabilities(manager.activeNetwork)) } catch (_: SecurityException) { false }
    }
    internal fun internetReady(caps: NetworkCapabilities?) = caps != null &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}

class ProcessingSettingsView(context: Context) : LinearLayout(context) {
    private var scope: CoroutineScope? = null
    init { render() }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope?.launch { try { ProviderRegistry.refresh(context); render() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { } }
    }
    override fun onDetachedFromWindow() { scope?.cancel(); scope = null; super.onDetachedFromWindow() }
    private fun render() {
        removeAllViews()
        orientation = VERTICAL
        val ink = ThemeSupport.text(context)
        val accent = ThemeSupport.accent(context)
        val pad = (16 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad, pad, pad)
        background = ThemeSupport.glassDrawable(context)
        addView(TextView(context).apply { text = "Defaults for new captures"; textSize = 16f; setTextColor(ink) })
        addView(TextView(context).apply {
            text = "Choose where Copy Text and Translate start for each new capture. Their tool selector changes only the current capture; closing Circle to Search restores these defaults. Local uses offline recognition and language packs. Local AI uses your on-device assistant. Online assistants follow your sharing, Local only and Ghost choices; Brave receives local OCR text instead of the screenshot. Local results remain available if assistance is unavailable."
            textSize = 13f; setTextColor(ink); setPadding(0, pad / 2, 0, pad / 2)
        })
        fun chooseDefault(mode: ProcessingMode, translation: Boolean) {
            if (ProcessingSettings.applyDefault(context, mode, translation)) { render(); return }
            val title = when (mode) {
                ProcessingMode.ONLINE -> ProcessingSettings.onlineProvider(context).title
                ProcessingMode.LOCAL_AI -> ProcessingSettings.localAiProvider(context).title
                else -> mode.title
            }
            val feature = if (translation) "Translate" else "Copy Text"
            android.app.AlertDialog.Builder(context, ThemeSupport.dialogTheme(context))
                .setTitle("Enable $title for $feature?")
                .setMessage("You previously disabled this feature. Enable it and use it for new captures? Your photo-sharing, Local only and Ghost choices still apply. This choice sends nothing.")
                .setPositiveButton("Enable and use default") { _, _ -> ProcessingSettings.applyDefault(context, mode, translation, enableFeature = true); render() }
                .setNegativeButton("Cancel") { _, _ -> render() }
                .setOnCancelListener { render() }.show()
        }
        addView(TextView(context).apply { text = "Copy Text"; textSize = 16f; setTextColor(ink) })
        val choices = RadioGroup(context)
        ProcessingMode.entries.forEachIndexed { index, mode ->
            choices.addView(RadioButton(context).apply {
                id = 0x435451 + index; text = if (mode == ProcessingMode.ONLINE) ProcessingSettings.onlineProvider(context).title else mode.title; textSize = 15f; setTextColor(ink)
                minHeight = (48 * resources.displayMetrics.density).toInt()
                buttonTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(accent, ink))
            })
        }
        choices.check(0x435451 + ProcessingSettings.preferred(context).ordinal)
        choices.setOnCheckedChangeListener { _, id -> ProcessingMode.entries.getOrNull(id - 0x435451)?.let { chooseDefault(it, false) } }
        addView(choices)
        addView(TextView(context).apply { text = "Translate"; textSize = 16f; setTextColor(ink); setPadding(0, pad, 0, pad / 2) })
        val translationChoices = RadioGroup(context)
        listOf(ProcessingMode.LOCAL, ProcessingMode.LOCAL_AI, ProcessingMode.ONLINE, ProcessingMode.BRAVE).forEach { mode ->
            translationChoices.addView(RadioButton(context).apply {
                id = 0x435461 + mode.ordinal
                text = when(mode) { ProcessingMode.ONLINE -> ProcessingSettings.onlineProvider(context).title; else -> mode.title }
                textSize = 15f; setTextColor(ink); minHeight = (48 * resources.displayMetrics.density).toInt()
                buttonTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(accent, ink))
            })
        }
        translationChoices.check(0x435461 + ProcessingSettings.translationPreferred(context).ordinal)
        translationChoices.setOnCheckedChangeListener { _, id -> ProcessingMode.entries.getOrNull(id - 0x435461)?.let { chooseDefault(it, true) } }
        addView(translationChoices)
        fun providerPicker(local: Boolean) {
            val chosen = if (local) ProcessingSettings.localAiProvider(context) else ProcessingSettings.onlineProvider(context)
            val records = ProviderRegistry.records.value.filter { it.enabled && it.vision && (it.kind == ProviderKind.LOCAL) == local }
            addView(TextView(context).apply { text = if (local) "On-device assistant" else "Online assistant"; textSize = 15f; setTextColor(ink); setPadding(0, pad, 0, 0) })
            val choices = records.map { it.title }.toMutableList()
            var selected = records.indexOfFirst { it.id == chosen.key }
            if (selected < 0) { selected = choices.size; choices += "Unavailable provider — select a replacement" }
            addView(Spinner(context).apply {
                setPopupBackgroundDrawable(ThemeSupport.glassDrawable(context))
                adapter = object : ArrayAdapter<String>(context, android.R.layout.simple_spinner_dropdown_item, choices) {
                    override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View = super.getView(position, convertView, parent).also { (it as? TextView)?.setTextColor(ink) }
                    override fun getDropDownView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View = super.getDropDownView(position, convertView, parent).also { (it as? TextView)?.setTextColor(ink) }
                }
                setSelection(selected, false)
                onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                    override fun onNothingSelected(parent: android.widget.AdapterView<*>?) { }
                    override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                        val provider = records.getOrNull(position)?.provider ?: return
                        if (provider == chosen) return
                        scope?.launch { try {
                            if (local) ProcessingSettings.setLocalAiProvider(context, provider) else ProcessingSettings.setOnlineProvider(context, provider)
                            render()
                        } catch (cancelled: CancellationException) { throw cancelled } catch (failure: Exception) { Toast.makeText(context, failure.message ?: "This assistant is unavailable.", Toast.LENGTH_LONG).show() } }
                    }
                }
            }, LayoutParams(-1, (48 * resources.displayMetrics.density).toInt()))
            val mode = if (local) ProcessingMode.LOCAL_AI else ProcessingMode.ONLINE
            listOf(false, true).forEach { translation ->
                val selected = if (translation) ProcessingSettings.translationPreferred(context) else ProcessingSettings.preferred(context)
                if (selected == mode && !ProcessingSettings.featureEnabled(context, mode, translation)) {
                    addView(Button(context).apply {
                        text = "Enable ${chosen.title} for ${if (translation) "Translate" else "Copy Text"}"
                        isAllCaps = false; setTextColor(ink)
                        setOnClickListener { chooseDefault(mode, translation) }
                    })
                }
            }
        }
        if (ProcessingMode.ONLINE in listOf(ProcessingSettings.preferred(context), ProcessingSettings.translationPreferred(context))) providerPicker(false)
        if (ProcessingMode.LOCAL_AI in listOf(ProcessingSettings.preferred(context), ProcessingSettings.translationPreferred(context))) providerPicker(true)
        listOf(false, true).forEach { translation ->
            val selected = if (translation) ProcessingSettings.translationPreferred(context) else ProcessingSettings.preferred(context)
            if (selected == ProcessingMode.BRAVE && !ProcessingSettings.featureEnabled(context, selected, translation)) addView(Button(context).apply {
                text = "Enable Brave for ${if (translation) "Translate" else "Copy Text"}"; isAllCaps = false; setTextColor(ink)
                setOnClickListener { chooseDefault(selected, translation) }
            })
        }
        addView(TextView(context).apply { text = "OCR performance"; textSize = 16f; setTextColor(ink); setPadding(0, pad, 0, pad / 2) })
        val ocrProfiles = RadioGroup(context)
        val ocrIds = listOf(OcrProfiles.AUTO, OcrProfiles.BALANCED, OcrProfiles.QUALITY)
        listOf("Auto · adaptive offline OCR", "Balanced · multilingual OCR", "Quality · additional offline readers").forEachIndexed { index, label ->
            ocrProfiles.addView(RadioButton(context).apply {
                id = 0x435481 + index; text = label; textSize = 14f; setTextColor(ink)
                minHeight = (48 * resources.displayMetrics.density).toInt()
                buttonTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(accent, ink))
            })
        }
        ocrProfiles.check(0x435481 + ocrIds.indexOf(OcrProfiles.selected(context)))
        ocrProfiles.setOnCheckedChangeListener { _, id -> ocrIds.getOrNull(id - 0x435481)?.let { OcrProfiles.select(context, it) } }
        addView(ocrProfiles)
        addView(TextView(context).apply { text = "Auto starts with Balanced and may add available Quality readers when local scan evidence supports them. Language support depends on the available recognition data. All profiles work offline; Quality takes longer."; textSize = 13f; setTextColor(ink) })
    }
}
