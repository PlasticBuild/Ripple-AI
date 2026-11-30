package com.plasticbuild.ripple

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File

data class SourcePatternStatus(
    val feedUrl: String = "", val version: Long = 0, val lastUpdateMillis: Long? = null,
    val busy: Boolean = false, val error: String? = null, val usingBundled: Boolean = true,
)

/** Explicit manual maintenance only; no scheduler, default publisher or page-triggered network. */
object SourcePatternUpdater {
    private const val URL_KEY = "source_pattern_feed_url"
    private const val ERROR_KEY = "source_pattern_last_error"
    private val mutable = MutableStateFlow(SourcePatternStatus())
    val state = mutable.asStateFlow()
    private val gate = Mutex()
    private var cacheKey: String? = null
    private var cachedRecord: StoredSourcePatterns? = null
    private var cacheFailure = false
    private fun prefs(context: Context) = context.getSharedPreferences("source_patterns", Context.MODE_PRIVATE)
    internal fun store(context: Context) = SourcePatternStore(File(context.noBackupFilesDir, "source-patterns/rules.json"))
    @Synchronized private fun record(context: Context): StoredSourcePatterns? {
        val key = File(context.noBackupFilesDir, "source-patterns/rules.json").absolutePath
        if (cacheKey != key) {
            val saved = runCatching { store(context).read() }
            cacheKey = key; cachedRecord = saved.getOrNull(); cacheFailure = saved.isFailure
        }
        return cachedRecord
    }
    @Synchronized private fun cache(context: Context, value: StoredSourcePatterns?) {
        cacheKey = File(context.noBackupFilesDir, "source-patterns/rules.json").absolutePath
        cachedRecord = value; cacheFailure = false
    }
    fun validFeedUrl(raw: String): String? = if (raw.any { it.isISOControl() }) null else PublicWebReader.safeUrl(raw.trim())
    @Synchronized fun refresh(context: Context): SourcePatternStatus {
        val saved = record(context)
        val preferences = prefs(context)
        val status = SourcePatternStatus(preferences.getString(URL_KEY, "").orEmpty(),
            saved?.manifest?.version ?: 0, saved?.updatedAt, mutable.value.busy,
            if (cacheFailure) "Stored patterns are invalid; bundled rules are active" else preferences.getString(ERROR_KEY, null),
            saved == null)
        mutable.value = status
        return status
    }
    @Synchronized fun configure(context: Context, url: String): SourcePatternStatus {
        check(gate.tryLock()) { "An update is already running" }
        try {
            val clean = if (url.isBlank()) "" else validFeedUrl(url) ?: throw IllegalArgumentException("Use a public HTTPS URL without credentials")
            check(prefs(context).edit().putString(URL_KEY, clean).remove(ERROR_KEY).commit()) { "Could not save the pattern URL" }
            return refresh(context)
        } finally { gate.unlock() }
    }
    @Synchronized fun reset(context: Context): SourcePatternStatus {
        check(gate.tryLock()) { "An update is already running" }
        try {
            store(context).reset()
            cache(context, null)
            prefs(context).edit().remove(ERROR_KEY).commit()
            return refresh(context)
        } finally { gate.unlock() }
    }
    suspend fun check(context: Context): SourcePatternStatus = check(context, SourcePatternHttp::fetch)
    internal suspend fun check(context: Context, fetch: suspend (String) -> ByteArray): SourcePatternStatus = withContext(Dispatchers.IO) {
        if (!gate.tryLock()) return@withContext refresh(context)
        try {
            val start = refresh(context)
            require(start.feedUrl.isNotEmpty()) { "Configure a public HTTPS pattern feed first" }
            mutable.value = start.copy(busy = true, error = null)
            val bytes = withTimeout(15_000) { fetch(start.feedUrl) }
            currentCoroutineContext().ensureActive()
            val installed = store(context).install(bytes, System.currentTimeMillis())
            cache(context, installed)
            prefs(context).edit().remove(ERROR_KEY).commit()
        } catch (cancelled: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            prefs(context).edit().putString(ERROR_KEY, "Pattern update timed out; previous rules retained").commit()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val reason = if (failure is IllegalArgumentException) failure.message ?: "Invalid pattern manifest"
                else "Pattern update failed; previous rules retained"
            prefs(context).edit().putString(ERROR_KEY, reason.take(180)).commit()
        } finally {
            mutable.value = mutable.value.copy(busy = false)
            gate.unlock()
            refresh(context)
        }
        mutable.value
    }
    internal fun manifest(context: Context): SourcePatternManifest = record(context)?.manifest ?: SourcePatternManifest(0, emptyList())
}
