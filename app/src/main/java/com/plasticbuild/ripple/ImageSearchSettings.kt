package com.plasticbuild.ripple

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Presentation choices narrow image lookups; they never grant online or source permission. */
internal object ImageSearchSettings {
    const val KEY = "image_search_sources"
    const val SEARXNG_OPT_IN = "image_search_searxng_v2"
    val keys = setOf(KEY, SEARXNG_OPT_IN)
    val SUPPORTED = VisualAppearanceLookup.SOURCES + OnlineSource.SEARXNG
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    private fun prefs(context: Context) = WorkspaceStore.base(context).getSharedPreferences("circle_custom", Context.MODE_PRIVATE)

    internal fun pickerSources(context: Context): List<OnlineSource> =
        SUPPORTED.filter { it != OnlineSource.SEARXNG || SearxngSettings.imagesReady(context) ||
            prefs(context).all[SEARXNG_OPT_IN] == true }

    fun sources(context: Context): List<OnlineSource> {
        val saved = prefs(context).all[KEY] as? Set<*>
        val defaults = VisualAppearanceLookup.SOURCES
        val searxOptIn = prefs(context).all[SEARXNG_OPT_IN] == true
        // Old endpoint/source choices never silently opt into the new transport.
        // Configuration, capability verification and explicit image selection are separate.
        val selected = saved?.let { values -> SUPPORTED.filter { it.name in values &&
            (it != OnlineSource.SEARXNG || searxOptIn) }.ifEmpty { defaults } } ?: defaults
        return OnlineSourceSettings.order(context).filter { it in selected }
    }
    fun fingerprint(context: Context) = sources(context).joinToString(",") { it.name }

    @Synchronized fun setSources(context: Context, sources: Collection<OnlineSource>): Boolean {
        require(sources.isNotEmpty() && sources.all { it in pickerSources(context) }) { "Choose at least one available image search source." }
        val canonical = SUPPORTED.filter { it in sources }
        if (!prefs(context).edit().putStringSet(KEY, canonical.map { it.name }.toSet())
                .putBoolean(SEARXNG_OPT_IN, OnlineSource.SEARXNG in canonical).commit()) return false
        changes.value++
        return true
    }
    @Synchronized fun setEnabled(context: Context, source: OnlineSource, enabled: Boolean): Boolean {
        require(source in pickerSources(context)) { "Choose an available image search source." }
        val current = sources(context)
        val next = if (enabled) (current + source).distinct() else current - source
        if (next.isEmpty()) return false
        return setSources(context, next)
    }
}

@Composable internal fun ImageSearchSettingsControls() {
    val context = LocalContext.current
    val revision by ImageSearchSettings.revision.collectAsState()
    val searxRevision by SearxngSettings.revision.collectAsState()
    val sources = remember(context, revision, searxRevision) { ImageSearchSettings.sources(context) }
    val pickerSources = ImageSearchSettings.pickerSources(context)
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text("Image search sources", style = MaterialTheme.typography.titleMedium)
        Text("Choose sources for reference photos in chat. Only the image query is sent, without chat history or original photos. Sources follow your web-source ranking and privacy settings. To add SearXNG, configure and test its image results under Search & browser → Web search sources, then select it here.",
            style = MaterialTheme.typography.bodySmall)
        pickerSources.forEach { source ->
            val selected = source in sources
            val label = when (source) { OnlineSource.GOOGLE -> "Google Images"; OnlineSource.BRAVE -> "Brave Images"; else -> source.title }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(selected, { ImageSearchSettings.setEnabled(context, source, it) },
                    enabled = !selected || sources.size > 1,
                    modifier = Modifier.testTag("image-search-source-${source.name.lowercase()}").semantics { contentDescription = label })
                Text(label)
            }
        }
    }
}
