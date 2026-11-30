package com.plasticbuild.ripple

import android.content.pm.PackageInstaller
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppUpdateSafetyTest {
    @get:Rule val temporary = TemporaryFolder()
    private val payload = ByteArray(3 * 1024 * 1024 + 17) { (it % 251).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
    private val start = "https://github.com/PlasticBuild/Ripple-AI/releases/download/build60-vc136/Ripple-build60-vc136.apk"
    private fun asset(bytes: Long = payload.size.toLong(), digest: String? = sha) = AppUpdateAsset("Ripple-build60-vc136.apk", start, bytes, digest)
    private fun release(code: Long = 136) = AppUpdateRelease(1, "build60-vc$code", "Ripple Build 60",
        "https://github.com/PlasticBuild/Ripple-AI/releases/tag/build60-vc$code", code, asset())

    private class Reply(url: URL, private val code: Int, private val body: ByteArray = ByteArray(0),
        private val headers: Map<String, String> = emptyMap(), private val length: Long = body.size.toLong(),
        private val stream: (() -> InputStream)? = null) : HttpURLConnection(url) {
        var disconnected = false
        override fun connect() = Unit
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun getResponseCode() = code
        override fun getContentLengthLong() = length
        override fun getHeaderField(name: String?) = headers[name]
        override fun getInputStream(): InputStream = stream?.invoke() ?: ByteArrayInputStream(body)
    }

    private fun redirectThenServe(final: String = "https://release-assets.githubusercontent.com/x/ripple.apk",
        body: ByteArray = payload, length: Long = body.size.toLong()): Pair<AppUpdateConnector, MutableList<String>> {
        val visited = mutableListOf<String>()
        return AppUpdateConnector { url ->
            visited += url.toString()
            if (url.toString() == start) Reply(url, 302, headers = mapOf("Location" to final)) else Reply(url, 200, body, length = length)
        } to visited
    }

    // --- Automatic check policy ---------------------------------------------------------------

    private val open = AppUpdateConditions(automaticEnabled = true, ghost = false, localOnly = false, internet = true, validated = true, dataSaver = false)

    @Test fun launchChecksRespectSwitchPrivacyNetworkAndDailyInterval() {
        val now = 10L * AppUpdatePolicy.CHECK_INTERVAL_MS
        assertTrue(AppUpdatePolicy.automaticCheckDue(open, 0L, now))
        assertTrue(AppUpdatePolicy.automaticCheckDue(open, now - AppUpdatePolicy.CHECK_INTERVAL_MS, now))
        assertFalse(AppUpdatePolicy.automaticCheckDue(open, now - AppUpdatePolicy.CHECK_INTERVAL_MS + 1, now))
        listOf(open.copy(automaticEnabled = false), open.copy(ghost = true), open.copy(localOnly = true), open.copy(internet = false),
            open.copy(validated = false), open.copy(dataSaver = true)).forEach { blocked ->
            assertFalse(blocked.toString(), AppUpdatePolicy.automaticCheckDue(blocked, 0L, now))
        }
        assertNotNull(AppUpdatePolicy.manualRefusal(open.copy(ghost = true)))
        assertNotNull(AppUpdatePolicy.manualRefusal(open.copy(internet = false)))
        assertNull(AppUpdatePolicy.manualRefusal(open.copy(localOnly = true, automaticEnabled = false)))
    }

    @Test fun laterSuppressesThatVersionForTheCooldownButNotANewerRelease() {
        val now = 100L * AppUpdatePolicy.LATER_COOLDOWN_MS
        val until = now + AppUpdatePolicy.LATER_COOLDOWN_MS
        assertTrue(AppUpdatePolicy.shouldPrompt(release(136), 0L, 0L, now))
        assertFalse(AppUpdatePolicy.shouldPrompt(release(136), 136L, until, now))
        assertFalse(AppUpdatePolicy.shouldPrompt(release(136), 136L, until, until - 1))
        assertTrue(AppUpdatePolicy.shouldPrompt(release(136), 136L, until, until))
        assertTrue(AppUpdatePolicy.shouldPrompt(release(137), 136L, until, now))
        // A deferral far beyond the cooldown (clock moved back) cannot silence prompts indefinitely.
        assertTrue(AppUpdatePolicy.shouldPrompt(release(136), 136L, until, now - AppUpdatePolicy.LATER_COOLDOWN_MS - 1))
    }

    @Test fun enteringGhostStopsNetworkWorkWithdrawsThePromptAndKeepsLocalState() {
        val offered = AppUpdateState.Available(release(), prompt = true)
        assertEquals(AppUpdateState.Idle, AppUpdatePolicy.afterGhost(AppUpdateState.Checking))
        assertEquals(offered.copy(prompt = false), AppUpdatePolicy.afterGhost(offered))
        val stopped = AppUpdatePolicy.afterGhost(AppUpdateState.Downloading(release(), 4096))
        assertEquals(AppUpdateState.Failed(AppUpdatePolicy.GHOST_STOPPED, release()), stopped)
        // Retry from the stopped state is itself refused while Ghost is on (action-time recheck).
        assertNotNull(AppUpdatePolicy.manualRefusal(open.copy(ghost = true)))
        val ready = AppUpdateState.Ready(release(), File("ripple.apk"), sha)
        listOf(AppUpdateState.Idle, AppUpdateState.UpToDate, offered.copy(prompt = false), ready,
            AppUpdateState.Installing(release()), AppUpdateState.Failed("x", null)).forEach {
            assertSame(it, AppUpdatePolicy.afterGhost(it))
        }
    }

    @Test fun actionTimeChecksRefuseGhostAndOfflineButNotLocalOnlyOrDisabledAutomaticChecks() {
        for (blocked in listOf(open.copy(ghost = true), open.copy(internet = false), open.copy(ghost = true, internet = false)))
            assertNotNull(blocked.toString(), AppUpdatePolicy.manualRefusal(blocked))
        for (allowed in listOf(open, open.copy(localOnly = true), open.copy(automaticEnabled = false), open.copy(validated = false), open.copy(dataSaver = true)))
            assertNull(allowed.toString(), AppUpdatePolicy.manualRefusal(allowed))
        // The automatic gate is stricter and is evaluated again inside the job before the request.
        assertFalse(AppUpdatePolicy.automaticCheckDue(open.copy(validated = false), 0L, 1L))
    }

    // --- Metadata request ----------------------------------------------------------------------

    @Test fun releaseListRequestIsUnauthenticatedBoundedAndNeverFollowsRedirects(): Unit = runBlocking {
        var seen: Reply? = null
        val json = AppUpdateNetwork.fetchReleases(AppUpdateRepository.DEFAULT, AppUpdateConnector { url ->
            Reply(url, 200, "[]".toByteArray()).also { seen = it }
        })
        assertEquals("[]", json)
        val request = requireNotNull(seen)
        assertEquals("https://api.github.com/repos/PlasticBuild/Ripple-AI/releases?per_page=10", request.url.toString())
        assertFalse(request.instanceFollowRedirects)
        assertNull(request.getRequestProperty("Authorization"))
        assertNull(request.getRequestProperty("Cookie"))
        assertEquals("application/vnd.github+json", request.getRequestProperty("Accept"))
        assertTrue(request.disconnected)
        for (code in listOf(301, 403, 404, 429, 500)) assertThrows(IOException::class.java) {
            runBlocking { AppUpdateNetwork.fetchReleases(AppUpdateRepository.DEFAULT, AppUpdateConnector { Reply(it, code) }) }
        }
        val huge = ByteArray(AppUpdateMetadata.MAX_RESPONSE_BYTES + 1) { '['.code.toByte() }
        assertThrows(IOException::class.java) { runBlocking {
            AppUpdateNetwork.fetchReleases(AppUpdateRepository.DEFAULT, AppUpdateConnector { Reply(it, 200, huge, length = -1) })
        } }
        assertThrows(IOException::class.java) { runBlocking {
            AppUpdateNetwork.fetchReleases(AppUpdateRepository.DEFAULT, AppUpdateConnector { Reply(it, 200, length = 2L * AppUpdateMetadata.MAX_RESPONSE_BYTES) })
        } }
    }

    // --- APK download ----------------------------------------------------------------------------

    @Test fun downloadFollowsOnlyGithubReleaseHostsAndReturnsTheVerifiedDigest(): Unit = runBlocking {
        val part = File(temporary.newFolder(), "ripple.apk.part")
        val (connector, visited) = redirectThenServe()
        var progress = 0L
        assertEquals(sha, AppUpdateNetwork.download(asset(), part, connector) { progress = it })
        assertArrayEquals(payload, part.readBytes())
        assertEquals(payload.size.toLong(), progress)
        assertEquals(listOf(start, "https://release-assets.githubusercontent.com/x/ripple.apk"), visited)
        for (bad in listOf("http://release-assets.githubusercontent.com/x", "https://example.com/x.apk",
            "https://user@objects.githubusercontent.com/x", "https://objects.githubusercontent.com:8443/x")) {
            val target = File(temporary.newFolder(), "bad.part")
            assertThrows(bad, IOException::class.java) { runBlocking { AppUpdateNetwork.download(asset(), target, redirectThenServe(bad).first) } }
            assertFalse(target.exists())
        }
    }

    @Test fun sizeAndDigestMismatchesAreRefusedAndLeaveNoPartialFile(): Unit = runBlocking {
        val folder = temporary.newFolder()
        val cases = listOf(
            asset() to redirectThenServe(length = payload.size + 1L).first,                     // advertised length differs
            asset() to redirectThenServe(body = payload + byteArrayOf(1), length = -1).first,   // more bytes than published
            asset() to redirectThenServe(body = payload.copyOf(payload.size - 1), length = -1).first, // truncated
            asset(digest = "b".repeat(64)) to redirectThenServe().first,                        // GitHub digest mismatch
            asset() to AppUpdateConnector { Reply(it, 500) },
            asset() to AppUpdateConnector { Reply(it, 302, headers = mapOf("Location" to start)) }) // redirect loop
        cases.forEachIndexed { index, (spec, connector) ->
            val part = File(folder, "case$index.part")
            assertThrows("case $index", IOException::class.java) { runBlocking { AppUpdateNetwork.download(spec, part, connector) } }
            assertFalse("case $index left a partial file", part.exists())
        }
        // Without a published digest the bytes still download; the APK identity check decides afterwards.
        assertEquals(sha, AppUpdateNetwork.download(asset(digest = null), File(folder, "nodigest.part"), redirectThenServe().first))
    }

    @Test fun cancellationStopsTheTransferAndDeletesThePartialFile() {
        val part = File(temporary.newFolder(), "cancel.part")
        val reply = object : InputStream() {
            var served = 0
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (served >= 1024 * 1024) throw CancellationException("cancelled by user")
                served += len; return len
            }
        }
        assertThrows(CancellationException::class.java) { runBlocking {
            AppUpdateNetwork.download(asset(), part, AppUpdateConnector { Reply(it, 200, length = payload.size.toLong()) { reply } })
        } }
        assertFalse(part.exists())
    }

    // --- APK identity -----------------------------------------------------------------------------

    @Test fun downloadedApkMustBeSamePackageSameSignerAndTheDeclaredNewerVersion() {
        val installed = AppPackageFacts("com.plasticbuild.ripple.qa59", 135, setOf("cert-a"))
        val good = installed.copy(versionCode = 136)
        AppUpdateArchiveCheck.validate(installed, good, 136)
        listOf(null, good.copy(packageName = "com.example.other"), good.copy(versionCode = 135), good.copy(versionCode = 134),
            good.copy(versionCode = 137), good.copy(signers = setOf("cert-b")), good.copy(signers = setOf("cert-a", "cert-b")),
            good.copy(signers = emptySet())).forEach { archive ->
            assertThrows(archive.toString(), IOException::class.java) { AppUpdateArchiveCheck.validate(installed, archive, 136) }
        }
        assertThrows(IOException::class.java) { AppUpdateArchiveCheck.validate(installed.copy(signers = emptySet()), good.copy(signers = emptySet()), 136) }
    }

    // --- Installer callbacks ---------------------------------------------------------------------------

    @Test fun onlyOurOwnSessionCanOpenAndroidsConfirmationAndNothingInstallsSilently() {
        val action = AppUpdateInstallReceiver.ACTION
        fun decide(status: Int, session: Int = 42, owned: Int = 42, confirmation: Boolean = true, name: String? = action) =
            AppUpdateInstallStatus.decide(name, session, owned, status, confirmation)
        assertEquals(AppUpdateInstallAction.CONFIRM, decide(PackageInstaller.STATUS_PENDING_USER_ACTION))
        assertEquals(AppUpdateInstallAction.FAILED, decide(PackageInstaller.STATUS_PENDING_USER_ACTION, confirmation = false))
        assertEquals(AppUpdateInstallAction.SUCCEEDED, decide(PackageInstaller.STATUS_SUCCESS))
        assertEquals(AppUpdateInstallAction.CANCELLED, decide(PackageInstaller.STATUS_FAILURE_ABORTED))
        assertEquals(AppUpdateInstallAction.FAILED, decide(PackageInstaller.STATUS_FAILURE_INVALID))
        assertEquals(AppUpdateInstallAction.FAILED, decide(PackageInstaller.STATUS_FAILURE_CONFLICT))
        assertEquals(AppUpdateInstallAction.IGNORE, decide(PackageInstaller.STATUS_PENDING_USER_ACTION, session = 41))
        assertEquals(AppUpdateInstallAction.IGNORE, decide(PackageInstaller.STATUS_PENDING_USER_ACTION, owned = -1, session = -1))
        assertEquals(AppUpdateInstallAction.IGNORE, decide(PackageInstaller.STATUS_SUCCESS, name = "android.intent.action.VIEW"))
        assertEquals(AppUpdateInstallAction.IGNORE, decide(PackageInstaller.STATUS_SUCCESS, name = null))
    }
}
