package com.plasticbuild.ripple

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray

internal data class RippleReleaseMetadata(val originalTitle: String, val versionCode: Int)

internal data class RippleReleaseNote(
    val title: String, val body: String,
    val originalTitle: String = title, val versionCode: Int? = null,
    val previousReleases: List<RippleReleaseMetadata> = emptyList(),
)

/** Bundled notes and an explicit acknowledgement; merely opening a screen never marks an update read. */
internal object RippleReleaseNotes {
    private val buildHeading = Regex("\\bbuild\\s*(\\d+(?:\\.\\d+)*)(?:\\s*rc\\s*(\\d+))?\\b", RegexOption.IGNORE_CASE)
    const val SEEN_KEY = "last_seen_whats_new_version"
    fun preferences(context: Context): SharedPreferences = context.getSharedPreferences("app_prefs", 0)
    fun pending(preferences: SharedPreferences, version: Int): Boolean =
        version > ((preferences.all[SEEN_KEY] as? Int) ?: 0).coerceAtLeast(0)

    fun acknowledge(preferences: SharedPreferences, version: Int) {
        val seen = (preferences.all[SEEN_KEY] as? Int) ?: 0
        preferences.edit().putInt(SEEN_KEY, maxOf(seen, version)).apply()
    }

    fun load(context: Context): List<RippleReleaseNote> =
        parse(context.assets.open("ripple-patch-notes.json").bufferedReader().use { it.readText() })

    /** Presentation labels are independent of Android's monotonically increasing version code. */
    fun archiveTitle(title: String): String = buildHeading.find(title)?.let { heading ->
        val candidate = heading.groupValues[2].takeIf { it.isNotEmpty() }
        "Build ${heading.groupValues[1]}" + (candidate?.let { " RC$it" } ?: "")
    } ?: title

    /** Normalize this entry's own old labels only; the immutable archive keeps its original text. */
    fun displayBody(note: RippleReleaseNote): String {
        val title = archiveTitle(note.title)
        val original = note.originalTitle.trim()
        val start = "(?<![\\p{L}\\p{N}_])"
        val end = "(?![\\p{L}\\p{N}_]|\\.\\d)"
        var body = note.body
        if (original.any { it.isDigit() }) {
            body = Regex(start + Regex.escape(original) + end, RegexOption.IGNORE_CASE)
                .replace(body) { title }
        }
        // Older entries lack Android metadata. Infer a code only from a complete
        // numeric Build heading, never a number inside a descriptive legacy title.
        val originalCode = Regex("(?:Beta\\s+)?Build\\s*(\\d+)", RegexOption.IGNORE_CASE)
            .matchEntire(original)?.groupValues?.get(1)
        listOfNotNull(note.versionCode?.toString(), originalCode).distinct().forEach { code ->
            body = Regex(start + "Build\\s*" + Regex.escape(code) + end, RegexOption.IGNORE_CASE)
                .replace(body) { title }
        }
        return body
    }

    fun forVersion(notes: List<RippleReleaseNote>, version: Int): RippleReleaseNote? =
        notes.firstOrNull { it.versionCode == version } ?: notes.firstNotNullOfOrNull { note ->
            note.previousReleases.firstOrNull { it.versionCode == version }?.let { previous ->
                note.copy(originalTitle = previous.originalTitle, versionCode = previous.versionCode)
            }
        } ?: notes.firstOrNull {
            // Support an older unrenumbered asset, but never mistake a new catalog
            // label (such as Build 53) for Android versionCode 53.
            it.versionCode == null && it.originalTitle == it.title &&
                Regex("(?:Beta\\s+)?Build\\s+$version", RegexOption.IGNORE_CASE).matches(it.title)
        }

    internal fun parse(document: String): List<RippleReleaseNote> {
        val entries = JSONArray(document)
        return List(entries.length()) { index ->
            val entry = entries.getJSONObject(index)
            RippleReleaseNote(entry.getString("title"), entry.getString("body"),
                originalTitle = entry.optString("originalTitle", entry.getString("title")),
                versionCode = entry.optInt("versionCode", 0).takeIf { it > 0 },
                previousReleases = entry.optJSONArray("previousReleases")?.let { previous ->
                    List(previous.length()) { releaseIndex ->
                        val release = previous.getJSONObject(releaseIndex)
                        RippleReleaseMetadata(release.getString("originalTitle"), release.getInt("versionCode"))
                    }
                } ?: emptyList())
        }
    }
}
