package com.plasticbuild.ripple

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/** Durable, bounded provenance for previews already fetched by the approved image lookup.
 * Reading or displaying this card never contacts an image host or a search provider. */
internal object VisualAppearanceCard {
    const val ATTACHMENT_NAME = "Ripple reference photos"
    const val PREFIX = "ripple-appearance-v1:"
    const val MAX_METADATA = 16_384
    const val MAX_JPEG_BYTES = 512 * 1024
    private const val MAX_JPEG_CHARS = (MAX_JPEG_BYTES + 2) / 3 * 4
    // Version1 SearXNG cards remain display-only. Version2 requires exact public
    // endpoint/query provenance before exposing any SearXNG result links.
    val SOURCES = listOf(OnlineSource.SEARXNG, OnlineSource.BRAVE, OnlineSource.DUCKDUCKGO, OnlineSource.GOOGLE)
    private fun validSources(sources: List<OnlineSource>) = sources.isNotEmpty() && sources.size <= SOURCES.size &&
        sources.distinct().size == sources.size && sources.all { it in SOURCES }

    data class Panel(val source: OnlineSource, val resultsUrl: String?, val title: String,
        val pageUrl: String?, val imageUrl: String?, val imageIndex: Int?, val detail: String, val checked: Boolean,
        val searchEndpoint: String? = null) {
        val label: String get() = when (source) { OnlineSource.GOOGLE -> "Google Images"; OnlineSource.BRAVE -> "Brave Images"; else -> source.title }
        val ready: Boolean get() = imageIndex != null
    }
    data class Data(val query: String, val panels: List<Panel>)

    /** Caller owns the resulting attachment under the ordinary chat/Ghost lifecycle. */
    suspend fun attachment(report: VisualAppearanceLookup.Report): LumoAttachment {
        val images = mutableListOf<LumoImage>()
        var handedOff = false
        try {
            val result = withContext(Dispatchers.Default) {
                if (!validSources(report.sources.map { it.source })) throw IOException("The image sources could not be verified.")
                val version = if (report.sources.any { it.searchEndpoint != null }) 2 else 1
                val query = (if (version == 2) report.query.takeIf { plain(it, 240) } else clean(report.query, 240))
                    ?.takeIf(String::isNotBlank) ?: throw IOException("Name the thing you want to see.")
                val panels = JSONArray()
                for (item in report.sources) {
                    currentCoroutineContext().ensureActive()
                    val resultsUrl = item.resultsUrl.takeIf { safeResultsUrl(item.source, it) }
                    if (item.searchEndpoint != null && (item.source != OnlineSource.SEARXNG ||
                            !safeSearxResults(item.searchEndpoint, query, item.resultsUrl)))
                        throw IOException("The SearXNG image source could not be verified.")
                    val pageUrl = item.pageUrl?.takeIf(::safePublicUrl)
                    val imageUrl = item.imageUrl?.takeIf(::safePublicUrl)
                    var detail = clean(item.detail, 240)
                    var imageIndex: Int? = null
                    if (item.jpeg != null && item.checked && imageUrl != null && (pageUrl != null || resultsUrl != null)) {
                        val bytes = decodeJpeg(item.jpeg)
                        val preview = bytes?.let { bitmap(it) }
                        bytes?.fill(0)
                        if (preview != null) {
                            imageIndex = images.size
                            images += LumoImage(item.jpeg, preview)
                        } else detail = "The downloaded photo preview could not be verified."
                    } else if (item.jpeg != null) detail = "The photo result could not be verified."
                    if (imageIndex == null && detail.isBlank()) detail = if (item.checked) "No usable photo preview was returned." else "This source was not checked."
                    val panel = JSONObject().put("source", item.source.name).put("resultsUrl", resultsUrl ?: JSONObject.NULL)
                        .put("title", clean(item.title, 180)).put("pageUrl", pageUrl ?: JSONObject.NULL)
                        .put("imageUrl", imageUrl ?: JSONObject.NULL).put("imageIndex", imageIndex ?: JSONObject.NULL)
                        .put("detail", detail).put("checked", item.checked)
                    if (version == 2) panel.put("searchEndpoint", item.searchEndpoint ?: JSONObject.NULL)
                    panels.put(panel)
                }
                val metadata = PREFIX + JSONObject().put("version", version).put("query", query).put("panels", panels)
                if (metadata.length > MAX_METADATA) throw IOException("The image result metadata exceeds the chat limit.")
                currentCoroutineContext().ensureActive()
                LumoAttachment(ATTACHMENT_NAME, images.toList(), text = metadata)
            }
            handedOff = true
            return result
        } finally { if (!handedOff) images.forEach { it.preview?.let { bitmap -> if (!bitmap.isRecycled) bitmap.recycle() } } }
    }

    fun isCard(attachment: LumoAttachment) = attachment.name == ATTACHMENT_NAME && attachment.text?.startsWith(PREFIX) == true

    /** Malformed saved or externally supplied metadata cannot create links or load pixels. */
    fun read(attachment: LumoAttachment): Data? = runCatching {
        if (!isCard(attachment) || attachment.pdf != null || attachment.document != null) return null
        val metadata = attachment.text ?: return null
        if (metadata.length > MAX_METADATA || attachment.images.size > SOURCES.size) return null
        val root = JSONObject(metadata.removePrefix(PREFIX))
        if (root.keys().asSequence().toSet() != setOf("version", "query", "panels") || root.get("version") !is Int || root.getInt("version") !in 1..2) return null
        val version = root.getInt("version")
        val query = root.get("query") as? String ?: return null
        if (!plain(query, 240) || query.isBlank()) return null
        val raw = root.getJSONArray("panels")
        if (raw.length() !in 1..SOURCES.size) return null
        val sources = (0 until raw.length()).map { index ->
            val name = raw.getJSONObject(index).get("source") as? String ?: return null
            OnlineSource.entries.firstOrNull { it.name == name } ?: return null
        }
        if (!validSources(sources)) return null
        val used = mutableListOf<Int>()
        val panels = sources.mapIndexed { index, expected ->
            val item = raw.getJSONObject(index)
            val keys = setOf("source", "resultsUrl", "title", "pageUrl", "imageUrl", "imageIndex", "detail", "checked") +
                if (version == 2) setOf("searchEndpoint") else emptySet()
            if (item.keys().asSequence().toSet() != keys) return null
            if (item.get("source") != expected.name || item.get("checked") !is Boolean) return null
            fun optional(key: String): String? {
                if (item.isNull(key)) return null
                return item.get(key) as? String ?: throw IOException("Malformed image result.")
            }
            val results = optional("resultsUrl")
            val page = optional("pageUrl")
            val image = optional("imageUrl")
            if (results != null && !safeResultsUrl(expected, results) || page != null && !safePublicUrl(page) || image != null && !safePublicUrl(image)) return null
            val endpoint = if (version == 2) optional("searchEndpoint") else null
            if (version == 2 && expected == OnlineSource.SEARXNG &&
                (endpoint == null || results == null || !safeSearxResults(endpoint, query, results))) return null
            if (expected != OnlineSource.SEARXNG && endpoint != null) return null
            val title = item.get("title") as? String ?: return null
            val detail = item.get("detail") as? String ?: return null
            if (!plain(title, 180) || !plain(detail, 240)) return null
            val checked = item.getBoolean("checked")
            val imageIndex = if (item.isNull("imageIndex")) null else (item.get("imageIndex") as? Int ?: return null)
            if (imageIndex != null) {
                if (!checked || image == null || page == null && results == null || imageIndex !in attachment.images.indices) return null
                used += imageIndex
            }
            val legacySearxng = expected == OnlineSource.SEARXNG && version == 1
            Panel(expected, results.takeUnless { legacySearxng }, title, page.takeUnless { legacySearxng },
                image.takeUnless { legacySearxng }, imageIndex, detail, checked, endpoint)
        }
        if (used != attachment.images.indices.toList()) return null
        if (attachment.images.any { image -> decodeJpeg(image.jpeg)?.let { it.fill(0); false } ?: true }) return null
        Data(query, panels)
    }.getOrNull()

    /** Decode only validated saved provenance. This does not fetch or re-resolve any URL. */
    fun report(attachment: LumoAttachment): VisualAppearanceLookup.Report? = read(attachment)?.let { card ->
        VisualAppearanceLookup.Report(card.query, card.panels.map { panel ->
            VisualAppearanceLookup.SourceResult(panel.source, panel.resultsUrl.orEmpty(), panel.title,
                panel.pageUrl, panel.imageUrl, panel.imageIndex?.let { attachment.images[it].jpeg },
                panel.detail, panel.checked, panel.searchEndpoint)
        })
    }

    private fun clean(value: String, limit: Int) = value.replace(Regex("\\s+|[\\p{Cntrl}]"), " ").trim().take(limit)
    private fun plain(value: String, limit: Int) = value.length <= limit && value.none(Char::isISOControl)

    private fun decodeJpeg(jpeg: String): ByteArray? {
        if (jpeg.length !in 4..MAX_JPEG_CHARS || jpeg.any { !it.isLetterOrDigit() && it !in "+/=" }) return null
        val bytes = runCatching { Base64.decode(jpeg, Base64.NO_WRAP) }.getOrNull() ?: return null
        if (Base64.encodeToString(bytes, Base64.NO_WRAP) != jpeg) { bytes.fill(0); return null }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        if (bytes.size !in 4..MAX_JPEG_BYTES || bytes[0] != 0xff.toByte() || bytes[1] != 0xd8.toByte()) { bytes.fill(0); return null }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outMimeType != "image/jpeg" || options.outWidth !in 1..512 || options.outHeight !in 1..512) { bytes.fill(0); return null }
        return bytes
    }
    private fun bitmap(bytes: ByteArray): Bitmap? = runCatching {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })
    }.getOrNull()

    private fun uri(value: String): URI? {
        if (value.length !in 1..2048 || value.any(Char::isISOControl) || '\\' in value || value.any(Char::isWhitespace)) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        if (uri.rawUserInfo != null || uri.host.isNullOrBlank() || uri.port != -1 && uri.port !in 1..65535) return null
        return uri
    }
    internal fun safePublicUrl(value: String): Boolean {
        // Match the approved lookup transport, including reserved addresses and ports.
        return PublicWebReader.safeUrl(value) != null
    }
    private fun safeSearxResults(endpoint: String, query: String, results: String): Boolean =
        SearxngSettings.canonicalEndpoint(endpoint) == endpoint && safePublicUrl(results) &&
            runCatching { SearxngSearch.resultsUrl(SearxngSettings.Snapshot(endpoint = endpoint), query,
                SearxngSearch.Category.IMAGES) == results }.getOrDefault(false)
    internal fun safeResultsUrl(source: OnlineSource, value: String): Boolean {
        val uri = uri(value) ?: return false
        val host = uri.host.lowercase(Locale.ROOT)
        val query = runCatching { uri.rawQuery.orEmpty().split('&').filter(String::isNotEmpty).associate { part ->
            val pair = part.split('=', limit = 2)
            URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair.getOrElse(1) { "" }, "UTF-8")
        } }.getOrNull() ?: return false
        if (query["q"].isNullOrBlank()) return false
        return when (source) {
            OnlineSource.BRAVE -> safePublicUrl(value) && host == "search.brave.com" && uri.path == "/images" && query.size == 1 && uri.rawFragment == null
            OnlineSource.DUCKDUCKGO -> safePublicUrl(value) && host in setOf("duckduckgo.com", "www.duckduckgo.com") && uri.path in setOf("", "/") && query["ia"] == "images"
            OnlineSource.GOOGLE -> safePublicUrl(value) && host in setOf("google.com", "www.google.com") && uri.path == "/search" && (query["udm"] == "2" || query["tbm"] == "isch")
            // Validate legacy saved metadata only; read() never exposes this engine link.
            OnlineSource.SEARXNG -> uri.path.endsWith("/search") && query["categories"] == "images" &&
                (uri.scheme == "https" || uri.scheme == "http" && host == "127.0.0.1") &&
                uri.rawFragment == null && !uri.rawPath.split('/').any { it == "." || it == ".." }
            else -> false
        }
    }
}

/** Selected sources keep their own slots, including blocked or unavailable results. */
@Composable
internal fun VisualAppearanceCarousel(attachment: LumoAttachment, text: Color, onOpenLink: (String) -> Unit) =
    VisualAppearanceCarousel(attachment, text, false, null, onOpenLink)

@Composable
internal fun VisualAppearanceCarousel(attachment: LumoAttachment, text: Color,
    retryEnabled: Boolean, onRetrySource: ((OnlineSource) -> Unit)?, onOpenLink: (String) -> Unit) {
    val card = remember(attachment) { VisualAppearanceCard.read(attachment) }
    if (card == null) {
        if (VisualAppearanceCard.isCard(attachment)) Text("Saved photo results could not be verified.",
            Modifier.padding(top = 8.dp).testTag("appearance-invalid"), color = text, style = MaterialTheme.typography.bodySmall)
        return
    }
    var selected by rememberSaveable(attachment.text) { mutableIntStateOf(card.panels.indexOfFirst { it.ready }.coerceAtLeast(0)) }
    val index = selected.coerceIn(card.panels.indices)
    val panel = card.panels[index]
    val preview = panel.imageIndex?.let { attachment.images.getOrNull(it)?.preview }?.takeUnless { it.isRecycled }
    Box(Modifier.fillMaxWidth().padding(top = 8.dp).testTag("appearance-carousel"), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 520.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Reference photos", color = text, style = MaterialTheme.typography.titleSmall)
            Text(card.query, color = text.copy(alpha = .8f), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(panel.label, Modifier.testTag("appearance-source").semantics { liveRegion = LiveRegionMode.Polite },
                color = text, style = MaterialTheme.typography.labelLarge)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val imageHeight = (maxWidth * .66f).coerceIn(160.dp, 300.dp)
                Box(Modifier.fillMaxWidth().height(imageHeight).clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh).testTag("appearance-photo-panel"), contentAlignment = Alignment.Center) {
                    if (preview != null) Image(preview.asImageBitmap(), "Photo result for ${card.query} from ${panel.label}",
                        Modifier.fillMaxSize().testTag("appearance-photo"), contentScale = ContentScale.Fit)
                    else Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(if (panel.ready) "Saved preview unavailable" else "Photo unavailable", color = text,
                            style = MaterialTheme.typography.titleSmall, modifier = Modifier.testTag("appearance-unavailable"))
                        Text(if (panel.ready) "The saved preview is unavailable. No image was downloaded again."
                            else panel.detail.ifBlank { "This source did not return a usable photo." },
                            color = text.copy(alpha = .8f), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            // Navigation sits directly below the photo, including unavailable source panels.
            if (card.panels.size > 1) Row(Modifier.fillMaxWidth().testTag("appearance-navigation"), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center) {
                IconButton(onClick = { selected = (index - 1).coerceAtLeast(0) }, enabled = index > 0,
                    modifier = Modifier.size(48.dp).testTag("appearance-previous")) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Previous image source", tint = text.copy(alpha = if (index > 0) 1f else .38f))
                }
                Spacer(Modifier.width(16.dp))
                Text("${index + 1} / ${card.panels.size}", Modifier.testTag("appearance-counter"), color = text,
                    style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.width(16.dp))
                IconButton(onClick = { selected = (index + 1).coerceAtMost(card.panels.lastIndex) }, enabled = index < card.panels.lastIndex,
                    modifier = Modifier.size(48.dp).testTag("appearance-next")) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Next image source", tint = text.copy(alpha = if (index < card.panels.lastIndex) 1f else .38f))
                }
            }
            if (panel.ready && panel.title.isNotBlank()) Text(panel.title, color = text, style = MaterialTheme.typography.bodySmall,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (panel.ready && panel.detail.isNotBlank()) Text(panel.detail, color = text.copy(alpha = .75f), style = MaterialTheme.typography.labelSmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!panel.ready && onRetrySource != null) TextButton(onClick = { onRetrySource(panel.source) },
                    enabled = retryEnabled, modifier = Modifier.testTag("appearance-retry-source")) {
                    Text("Retry ${panel.label}", color = text.copy(alpha = if (retryEnabled) 1f else .45f))
                }
                val attribution = if (panel.ready) panel.pageUrl ?: panel.imageUrl else null
                if (attribution != null) TextButton(onClick = { onOpenLink(attribution) }, Modifier.weight(1f).testTag("appearance-attribution")) {
                    Text("Photo source · ${URI(attribution).host}", color = text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (panel.resultsUrl != null) TextButton(onClick = { onOpenLink(panel.resultsUrl) }, enabled = panel.checked,
                    modifier = Modifier.weight(1f).testTag("appearance-search-link")) {
                    Text("${panel.label} results", color = text.copy(alpha = if (panel.checked) 1f else .45f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
