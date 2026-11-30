package com.plasticbuild.ripple

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** Public, read-only GitHub repository that hosts Ripple release APKs. No token is ever used. */
internal data class AppUpdateRepository(val owner: String, val name: String) {
    val slug get() = "$owner/$name"
    companion object {
        val DEFAULT = AppUpdateRepository("PlasticBuild", "Ripple-AI")
        private val ownerPattern = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?")
        private val repositoryPattern = Regex("[A-Za-z0-9_](?:[A-Za-z0-9._-]{0,98}[A-Za-z0-9_])?")
        fun parse(value: String): AppUpdateRepository? {
            val parts = value.trim().split('/')
            if (parts.size != 2 || !parts[0].matches(ownerPattern) || !parts[1].matches(repositoryPattern)) return null
            return AppUpdateRepository(parts[0], parts[1])
        }
    }
}

internal data class AppUpdateAsset(val name: String, val url: String, val bytes: Long, val sha256: String?)
/** versionCode is the release's declared hint; the downloaded APK's own versionCode is authoritative. */
internal data class AppUpdateRelease(val id: Long, val tag: String, val title: String, val pageUrl: String,
    val versionCode: Long, val asset: AppUpdateAsset)

/**
 * Release selection from the GitHub REST "list releases" response. Drafts and prereleases are skipped.
 * A release qualifies only with exactly one uploaded `.apk` asset on this repository's download path and a
 * declared `vc<versionCode>` in the asset name or tag (both must agree when present). The hint only decides
 * whether to offer a download; the APK itself must later prove package, signer and the same newer versionCode.
 */
internal object AppUpdateMetadata {
    const val MAX_RESPONSE_BYTES = 1024 * 1024
    const val MAX_APK_BYTES = 1L shl 30
    private const val MAX_RELEASES = 30
    private val hint = Regex("(?i)(?<![a-z0-9])vc([0-9]{1,9})(?![0-9])")
    private val assetName = Regex("[A-Za-z0-9._+-]{1,200}")
    private val digest = Regex("sha256:([a-f0-9]{64})")
    private val types = setOf("application/vnd.android.package-archive", "application/octet-stream")

    fun versionHint(text: String): Long? = hint.findAll(text).map { it.groupValues[1].toLong() }.distinct().toList().singleOrNull()

    fun select(json: String, repository: AppUpdateRepository, installedVersionCode: Long): AppUpdateRelease? {
        val releases = try { JSONArray(json) } catch (_: JSONException) { throw IOException("GitHub returned an unexpected release list.") }
        var best: AppUpdateRelease? = null
        for (index in 0 until minOf(releases.length(), MAX_RELEASES)) {
            val candidate = releases.optJSONObject(index)?.let { release(it, repository) } ?: continue
            if (candidate.versionCode > installedVersionCode && (best == null || candidate.versionCode > best.versionCode)) best = candidate
        }
        return best
    }

    private fun release(json: JSONObject, repository: AppUpdateRepository): AppUpdateRelease? {
        if (json.optBoolean("draft", true) || json.optBoolean("prerelease", true)) return null
        val id = json.optLong("id", 0L).takeIf { it > 0 } ?: return null
        val tag = json.optString("tag_name").takeIf { it.length in 1..128 } ?: return null
        val title = clean(json.optString("name").ifBlank { tag }).take(120)
        val page = json.optString("html_url")
        if (!page.startsWith("https://github.com/${repository.slug}/releases/")) return null
        val apks = (json.optJSONArray("assets") ?: return null).let { assets ->
            (0 until minOf(assets.length(), 100)).mapNotNull { assets.optJSONObject(it) }
                .filter { it.optString("name").endsWith(".apk", ignoreCase = true) }
        }
        val asset = apks.singleOrNull()?.let { asset(it, repository) } ?: return null
        val fromAsset = versionHint(asset.name)
        val fromTag = versionHint(tag)
        if (fromAsset != null && fromTag != null && fromAsset != fromTag) return null
        val versionCode = fromAsset ?: fromTag ?: return null
        return AppUpdateRelease(id, tag, title, page, versionCode, asset)
    }

    private fun asset(json: JSONObject, repository: AppUpdateRepository): AppUpdateAsset? {
        val name = json.optString("name").takeIf { it.matches(assetName) } ?: return null
        if (json.optString("state") != "uploaded" || json.optString("content_type") !in types) return null
        val bytes = json.optLong("size", 0L).takeIf { it in 1..MAX_APK_BYTES } ?: return null
        val url = json.optString("browser_download_url")
        val prefix = "https://github.com/${repository.slug}/releases/download/"
        if (!url.startsWith(prefix) || !url.endsWith("/$name") || '?' in url || '#' in url || ".." in url.removePrefix(prefix)) return null
        val sha = if (json.isNull("digest") || !json.has("digest")) null
            else digest.matchEntire(json.optString("digest"))?.groupValues?.get(1) ?: return null
        return AppUpdateAsset(name, url, bytes, sha)
    }

    private fun clean(text: String) = text.filter { it >= ' ' && it != '\u007f' }.trim()
}

/** Inputs for automatic-check eligibility, read at launch time. */
internal data class AppUpdateConditions(val automaticEnabled: Boolean, val ghost: Boolean, val localOnly: Boolean,
    val internet: Boolean, val validated: Boolean, val dataSaver: Boolean)

internal object AppUpdatePolicy {
    const val CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000
    const val LATER_COOLDOWN_MS = 7L * 24 * 60 * 60 * 1000

    /** Launch checks never run in Ghost, Local only, Data Saver or without a validated connection. */
    fun automaticCheckDue(conditions: AppUpdateConditions, lastCheckAt: Long, now: Long): Boolean =
        conditions.automaticEnabled && !conditions.ghost && !conditions.localOnly && conditions.internet &&
            conditions.validated && !conditions.dataSaver && (lastCheckAt <= 0L || now < lastCheckAt || now - lastCheckAt >= CHECK_INTERVAL_MS)

    /** An explicit check is refused only in Ghost or without a connection; it sends no chat data. */
    fun manualRefusal(conditions: AppUpdateConditions): String? = when {
        conditions.ghost -> "Ghost mode is on. Update checks stay off while Ghost is active. Nothing was sent."
        !conditions.internet -> "No internet connection. Nothing was sent."
        else -> null
    }

    const val GHOST_STOPPED = "Ghost mode is on. Update network work stopped; nothing more was sent."

    /** State after Ghost starts: network work stops and an unanswered prompt is withdrawn. Local files are untouched. */
    fun afterGhost(state: AppUpdateState): AppUpdateState = when (state) {
        AppUpdateState.Checking -> AppUpdateState.Idle
        is AppUpdateState.Available -> if (state.prompt) state.copy(prompt = false) else state
        is AppUpdateState.Downloading -> AppUpdateState.Failed(GHOST_STOPPED, state.release)
        else -> state
    }

    /** Later suppresses this version and older ones for the cooldown; a strictly newer release may prompt again. */
    fun shouldPrompt(release: AppUpdateRelease, deferredVersionCode: Long, deferredUntil: Long, now: Long): Boolean =
        release.versionCode > deferredVersionCode || now >= deferredUntil || now < deferredUntil - LATER_COOLDOWN_MS
}

internal fun interface AppUpdateConnector { fun open(url: URL): HttpURLConnection }

/** Bounded HTTPS only: the GitHub API for metadata, then GitHub release download hosts for the APK. */
internal object AppUpdateNetwork {
    val DOWNLOAD_HOSTS = setOf("github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com")
    private const val USER_AGENT = "Ripple-app-updater"

    fun releasesUrl(repository: AppUpdateRepository) = URL("https://api.github.com/repos/${repository.slug}/releases?per_page=10")

    suspend fun fetchReleases(repository: AppUpdateRepository, connector: AppUpdateConnector): String {
        currentCoroutineContext().ensureActive()
        val connection = connector.open(releasesUrl(repository))
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 15_000; connection.readTimeout = 20_000
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            connection.setRequestProperty("User-Agent", USER_AGENT)
            when (val code = connection.responseCode) {
                200 -> Unit
                403, 429 -> throw IOException("GitHub is limiting update checks right now. Try again later.")
                404 -> throw IOException("The update repository was not found or is not public.")
                else -> throw IOException("GitHub returned HTTP $code. Try again later.")
            }
            if (connection.contentLengthLong > AppUpdateMetadata.MAX_RESPONSE_BYTES) throw IOException("GitHub's release list was unexpectedly large.")
            val output = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer); if (count < 0) break
                    if (output.size() + count > AppUpdateMetadata.MAX_RESPONSE_BYTES) throw IOException("GitHub's release list was unexpectedly large.")
                    output.write(buffer, 0, count)
                }
            }
            return output.toString(Charsets.UTF_8.name())
        } finally { connection.disconnect() }
    }

    /** Streams exactly asset.bytes into [part] and returns its SHA-256; deletes [part] on any failure or cancellation. */
    suspend fun download(asset: AppUpdateAsset, part: File, connector: AppUpdateConnector, progress: (Long) -> Unit = {}): String {
        if (part.exists() && !part.delete()) throw IOException("Could not replace an earlier partial update.")
        var url = URL(asset.url)
        var live: HttpURLConnection? = null
        try {
            for (hop in 0..5) {
                currentCoroutineContext().ensureActive()
                if (url.protocol != "https" || url.host.lowercase() !in DOWNLOAD_HOSTS || url.userInfo != null || (url.port != -1 && url.port != 443))
                    throw IOException("The update download left GitHub's release hosts.")
                val connection = connector.open(url).also { live = it }
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 15_000; connection.readTimeout = 30_000
                connection.setRequestProperty("Accept-Encoding", "identity")
                connection.setRequestProperty("User-Agent", USER_AGENT)
                val code = connection.responseCode
                if (code in setOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location") ?: throw IOException("GitHub sent an invalid redirect.")
                    url = URL(url, location)
                    connection.disconnect(); live = null
                    continue
                }
                if (code != 200) throw IOException("The update download returned HTTP $code.")
                val advertised = connection.contentLengthLong
                if (advertised >= 0L && advertised != asset.bytes) throw IOException("The update download had an unexpected size.")
                val digest = MessageDigest.getInstance("SHA-256")
                var written = 0L
                var reported = 0L
                connection.inputStream.use { input -> FileOutputStream(part).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer); if (count < 0) break
                        if (written + count > asset.bytes) throw IOException("The update download was larger than published.")
                        output.write(buffer, 0, count); digest.update(buffer, 0, count); written += count
                        if (written - reported >= 1024 * 1024) { reported = written; progress(written) }
                    }
                    output.fd.sync()
                } }
                currentCoroutineContext().ensureActive()
                if (written != asset.bytes) throw IOException("The update download was interrupted. Try again.")
                progress(written)
                val sha = hex(digest.digest())
                if (asset.sha256 != null && sha != asset.sha256) throw IOException("The downloaded update did not match GitHub's SHA-256 digest.")
                return sha
            }
            throw IOException("GitHub redirected the update download too many times.")
        } catch (failure: Throwable) {
            part.delete()
            throw failure
        } finally { live?.disconnect() }
    }

    fun sha256(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(256 * 1024)
        while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        hex(digest.digest())
    }

    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}

/** Identity facts compared before Android's own installer checks. */
internal data class AppPackageFacts(val packageName: String, val versionCode: Long, val signers: Set<String>)

internal object AppUpdateArchiveCheck {
    fun validate(installed: AppPackageFacts, archive: AppPackageFacts?, declaredVersionCode: Long) {
        if (archive == null) throw IOException("The downloaded file is not a readable Android app.")
        if (archive.packageName != installed.packageName) throw IOException("The downloaded APK is for a different app.")
        if (archive.versionCode <= installed.versionCode) throw IOException("The downloaded APK is not newer than the installed Ripple.")
        if (archive.versionCode != declaredVersionCode) throw IOException("The downloaded APK's version does not match its release.")
        if (installed.signers.isEmpty() || archive.signers != installed.signers)
            throw IOException("The downloaded APK is not signed by the same key as the installed Ripple.")
    }

    fun installed(context: Context): AppPackageFacts {
        val manager = context.packageManager
        @Suppress("DEPRECATION")
        val info = manager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        return facts(info) ?: throw IOException("Ripple's installed signature could not be read.")
    }

    @Suppress("DEPRECATION")
    fun archive(context: Context, file: File): AppPackageFacts? = try {
        val info = context.packageManager.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES)
        info?.let(::facts)
    } catch (_: Exception) { null }

    private fun facts(info: PackageInfo): AppPackageFacts? {
        val signers = info.signingInfo?.apkContentsSigners?.map { AppUpdateNetwork.hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }
            ?.toSet().orEmpty()
        return AppPackageFacts(info.packageName ?: return null, info.longVersionCode, signers)
    }
}

internal enum class AppUpdateInstallAction { CONFIRM, SUCCEEDED, CANCELLED, FAILED, IGNORE }

/** Only callbacks for Ripple's own current session are acted on; the user must confirm in Android's installer. */
internal object AppUpdateInstallStatus {
    fun decide(action: String?, sessionId: Int, ownedSession: Int, status: Int, hasConfirmation: Boolean): AppUpdateInstallAction = when {
        action != AppUpdateInstallReceiver.ACTION || sessionId <= 0 || sessionId != ownedSession -> AppUpdateInstallAction.IGNORE
        status == PackageInstaller.STATUS_PENDING_USER_ACTION -> if (hasConfirmation) AppUpdateInstallAction.CONFIRM else AppUpdateInstallAction.FAILED
        status == PackageInstaller.STATUS_SUCCESS -> AppUpdateInstallAction.SUCCEEDED
        status == PackageInstaller.STATUS_FAILURE_ABORTED -> AppUpdateInstallAction.CANCELLED
        else -> AppUpdateInstallAction.FAILED
    }
}

internal sealed interface AppUpdateState {
    val release: AppUpdateRelease? get() = null
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data object UpToDate : AppUpdateState
    /** prompt: an eligible launch check found it and the user has not answered yet. */
    data class Available(override val release: AppUpdateRelease, val prompt: Boolean) : AppUpdateState
    data class Downloading(override val release: AppUpdateRelease, val bytes: Long) : AppUpdateState
    data class Ready(override val release: AppUpdateRelease, val file: File, val sha256: String) : AppUpdateState
    data class Installing(override val release: AppUpdateRelease) : AppUpdateState
    data class Failed(val message: String, override val release: AppUpdateRelease?) : AppUpdateState
}

/** GitHub Releases updater. Checks may be automatic; download and install always need an explicit user action. */
internal object AppUpdates {
    private const val AUTO = "app_update_automatic_checks"
    private const val REPOSITORY = "app_update_repository"
    private const val LAST_CHECK = "app_update_last_check"
    private const val DEFERRED_VERSION = "app_update_deferred_version"
    private const val DEFERRED_UNTIL = "app_update_deferred_until"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow<AppUpdateState>(AppUpdateState.Idle)
    val state: StateFlow<AppUpdateState> = mutable.asStateFlow()
    private val changes = MutableStateFlow(0L)
    val revision: StateFlow<Long> = changes.asStateFlow()
    private val launchChecked = AtomicBoolean(false)
    private var job: Job? = null
    @Volatile private var ownedSession = -1
    @Volatile private var lastReady: AppUpdateState.Ready? = null
    @Volatile internal var connector: AppUpdateConnector = AppUpdateConnector { it.openConnection() as HttpURLConnection }

    private fun prefs(context: Context) = WorkspaceStore.base(context).getSharedPreferences("circle_custom", Context.MODE_PRIVATE)
    fun automaticChecks(context: Context) = prefs(context).getBoolean(AUTO, true)
    fun setAutomaticChecks(context: Context, enabled: Boolean) { prefs(context).edit().putBoolean(AUTO, enabled).apply(); changes.value++ }
    fun repository(context: Context): AppUpdateRepository =
        prefs(context).getString(REPOSITORY, null)?.let(AppUpdateRepository::parse) ?: AppUpdateRepository.DEFAULT
    fun setRepository(context: Context, value: String): Boolean {
        val parsed = AppUpdateRepository.parse(value) ?: return false
        prefs(context).edit().putString(REPOSITORY, parsed.slug).apply(); changes.value++
        return true
    }
    fun installedVersionCode(context: Context): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
    fun directory(context: Context) = File(context.applicationContext.noBackupFilesDir, "app-update")

    /** Latest Ghost state reported by the visible home chat; Keep Ghost is read from preferences each time. */
    @Volatile private var ghostActive = false

    fun conditions(context: Context, ghost: Boolean = false): AppUpdateConditions {
        val network = DeviceConnectivity.read(context)
        val dataSaver = runCatching {
            context.getSystemService(ConnectivityManager::class.java)?.restrictBackgroundStatus ==
                ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        }.getOrDefault(true)
        return AppUpdateConditions(automaticChecks(context), ghost || ghostActive || GhostPreferences.keepOn(context),
            ChatRoutingSettings.localOnly(context), network.internet == true, network.validated == true, dataSaver)
    }

    /** Entering Ghost cancels any check or download in flight and withdraws an unanswered prompt. */
    @Synchronized fun setGhost(context: Context, ghost: Boolean) {
        ghostActive = ghost || GhostPreferences.keepOn(context)
        if (!ghostActive) return
        // Checks and downloads (including a silent automatic check) are network work; an install session is not.
        if (networkJob && job?.isActive == true) job?.cancel()
        mutable.value = AppUpdatePolicy.afterGhost(mutable.value)
    }
    @Volatile private var networkJob = false

    /** At most once per process and once per interval; failures stay silent and nothing is downloaded. */
    @Synchronized fun launchCheck(context: Context, ghost: Boolean) {
        if (!launchChecked.compareAndSet(false, true) || job?.isActive == true) return
        val app = context.applicationContext
        if (ghost) ghostActive = true
        // One serialized owner: stale-file cleanup and the optional check never overlap a download or install.
        networkJob = true
        job = scope.launch {
            directory(app).listFiles()?.forEach { it.delete() } // An earlier download is re-fetched and re-verified.
            if (AppUpdatePolicy.automaticCheckDue(conditions(app), prefs(app).getLong(LAST_CHECK, 0L), System.currentTimeMillis()))
                runCheck(app, automatic = true)
        }
    }

    @Synchronized fun check(context: Context, ghost: Boolean) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        AppUpdatePolicy.manualRefusal(conditions(app, ghost))?.let { mutable.value = AppUpdateState.Failed(it, null); return }
        networkJob = true
        job = scope.launch { runCheck(app, automatic = false, ghost = ghost) }
    }

    private suspend fun runCheck(app: Context, automatic: Boolean, ghost: Boolean = false) {
        // Conditions are re-read inside the owning job, immediately before any request.
        val current = conditions(app, ghost)
        if (automatic && !AppUpdatePolicy.automaticCheckDue(current, prefs(app).getLong(LAST_CHECK, 0L), System.currentTimeMillis())) return
        AppUpdatePolicy.manualRefusal(current)?.let { if (!automatic) mutable.value = AppUpdateState.Failed(it, null); return }
        run {
            if (!automatic) mutable.value = AppUpdateState.Checking
            prefs(app).edit().putLong(LAST_CHECK, System.currentTimeMillis()).apply()
            try {
                val repository = repository(app)
                val release = AppUpdateMetadata.select(AppUpdateNetwork.fetchReleases(repository, connector), repository, installedVersionCode(app))
                val preferences = prefs(app)
                currentCoroutineContext().ensureActive()
                mutable.value = if (privateNow(app, ghost)) AppUpdateState.Idle
                    else if (release == null) (if (automatic) AppUpdateState.Idle else AppUpdateState.UpToDate)
                    else AppUpdateState.Available(release, automatic && AppUpdatePolicy.shouldPrompt(release,
                        preferences.getLong(DEFERRED_VERSION, 0L), preferences.getLong(DEFERRED_UNTIL, 0L), System.currentTimeMillis()))
            } catch (cancelled: CancellationException) {
                mutable.value = AppUpdateState.Idle; throw cancelled
            } catch (failure: Exception) {
                mutable.value = if (automatic) AppUpdateState.Idle
                    else AppUpdateState.Failed(failure.message ?: "Could not check for updates. Try again later.", null)
            }
        }
    }

    /** Later: no prompt for this version (or older) during the cooldown. */
    fun later(context: Context) {
        val release = mutable.value.release ?: return
        prefs(context).edit().putLong(DEFERRED_VERSION, release.versionCode)
            .putLong(DEFERRED_UNTIL, System.currentTimeMillis() + AppUpdatePolicy.LATER_COOLDOWN_MS).apply()
        (mutable.value as? AppUpdateState.Available)?.let { mutable.value = it.copy(prompt = false) }
    }

    private fun privateNow(app: Context, ghost: Boolean) = ghost || ghostActive || GhostPreferences.keepOn(app)

    /** Explicit Update/Retry. Ghost and connectivity are rechecked now and again inside the job before any request. */
    @Synchronized fun download(context: Context, ghost: Boolean) {
        if (job?.isActive == true) return
        val release = when (val current = mutable.value) {
            is AppUpdateState.Available -> current.release
            is AppUpdateState.Failed -> current.release ?: return
            else -> return
        }
        val app = context.applicationContext
        AppUpdatePolicy.manualRefusal(conditions(app, ghost))?.let { mutable.value = AppUpdateState.Failed(it, release); return }
        networkJob = true
        job = scope.launch {
            val folder = directory(app)
            val part = File(folder, "ripple-${release.versionCode}.apk.part")
            val target = File(folder, "ripple-${release.versionCode}.apk")
            try {
                AppUpdatePolicy.manualRefusal(conditions(app, ghost))?.let { throw IOException(it) }
                if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Could not prepare private update storage.")
                folder.listFiles()?.forEach { it.delete() }
                if (folder.usableSpace < release.asset.bytes + 64L * 1024 * 1024) throw IOException("Not enough free storage for the update.")
                mutable.value = AppUpdateState.Downloading(release, 0L)
                val sha = AppUpdateNetwork.download(release.asset, part, connector) {
                    // Entering Ghost cancels this job; never re-publish progress after that.
                    if (privateNow(app, ghost)) throw CancellationException("Ghost mode started")
                    mutable.value = AppUpdateState.Downloading(release, it)
                }
                AppUpdateArchiveCheck.validate(AppUpdateArchiveCheck.installed(app), AppUpdateArchiveCheck.archive(app, part), release.versionCode)
                if (!part.renameTo(target)) throw IOException("Could not finish saving the update.")
                mutable.value = AppUpdateState.Ready(release, target, sha).also { lastReady = it }
            } catch (cancelled: CancellationException) {
                part.delete(); target.delete()
                mutable.value = if (privateNow(app, ghost)) AppUpdatePolicy.afterGhost(AppUpdateState.Downloading(release, 0L))
                    else AppUpdateState.Available(release, false)
                throw cancelled
            } catch (failure: Exception) {
                part.delete(); target.delete()
                mutable.value = AppUpdateState.Failed(failure.message ?: "The update download failed. Try again.", release)
            }
        }
    }

    fun cancel() { job?.cancel() }

    fun canInstall(context: Context) = context.packageManager.canRequestPackageInstalls()

    /** Opens Android's own "Install unknown apps" page for Ripple; the user decides. */
    fun openInstallPermission(context: Context) {
        context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Re-verifies the private file, then hands it to Android's installer, which always asks the user to confirm. */
    @Synchronized fun install(context: Context) {
        if (job?.isActive == true) return
        val ready = mutable.value as? AppUpdateState.Ready ?: return
        val app = context.applicationContext
        if (!canInstall(app)) return
        networkJob = false
        job = scope.launch {
            var session = -1
            val installer = app.packageManager.packageInstaller
            try {
                if (ready.file.length() != ready.release.asset.bytes || AppUpdateNetwork.sha256(ready.file) != ready.sha256)
                    throw IOException("The saved update changed. Download it again.")
                AppUpdateArchiveCheck.validate(AppUpdateArchiveCheck.installed(app), AppUpdateArchiveCheck.archive(app, ready.file), ready.release.versionCode)
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(app.packageName)
                    setSize(ready.file.length())
                    setInstallReason(PackageManager.INSTALL_REASON_USER)
                    if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                }
                session = installer.createSession(params)
                installer.openSession(session).use { open ->
                    ready.file.inputStream().use { input -> open.openWrite("ripple-update.apk", 0, ready.file.length()).use { output ->
                        input.copyTo(output, 256 * 1024); open.fsync(output)
                    } }
                    ownedSession = session
                    mutable.value = AppUpdateState.Installing(ready.release)
                    val intent = Intent(app, AppUpdateInstallReceiver::class.java).setAction(AppUpdateInstallReceiver.ACTION)
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    open.commit(PendingIntent.getBroadcast(app, session, intent, flags).intentSender)
                }
            } catch (failure: Exception) {
                if (session > 0) try { installer.abandonSession(session) } catch (_: Exception) { }
                ownedSession = -1
                mutable.value = AppUpdateState.Failed(failure.message ?: "Android could not start the update.", ready.release)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun confirmation(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        else intent.getParcelableExtra(Intent.EXTRA_INTENT)

    internal fun installResult(context: Context, intent: Intent) {
        val confirmation = confirmation(intent)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val release = mutable.value.release
        when (AppUpdateInstallStatus.decide(intent.action, intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1),
            ownedSession, status, confirmation != null)) {
            AppUpdateInstallAction.IGNORE -> Unit
            AppUpdateInstallAction.CONFIRM -> try {
                context.startActivity(requireNotNull(confirmation).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
                ownedSession = -1
                mutable.value = AppUpdateState.Failed("Android's installer could not open. Try again.", release)
            }
            AppUpdateInstallAction.SUCCEEDED -> { ownedSession = -1; mutable.value = AppUpdateState.Idle }
            AppUpdateInstallAction.CANCELLED -> {
                ownedSession = -1
                // The verified file is kept for another explicit Install; it is re-verified then.
                mutable.value = lastReady?.takeIf { it.file.isFile } ?: AppUpdateState.Idle
            }
            AppUpdateInstallAction.FAILED -> {
                ownedSession = -1
                val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)?.filter { it >= ' ' }?.take(160)
                mutable.value = AppUpdateState.Failed("Android did not install the update" + (detail?.let { ": $it" } ?: "."), release)
            }
        }
    }
}

/** Non-exported: only Ripple's own PendingIntent reaches it. */
class AppUpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) { AppUpdates.installResult(context, intent) }
    companion object { const val ACTION = "com.plasticbuild.ripple.action.APP_UPDATE_INSTALL_STATUS" }
}
