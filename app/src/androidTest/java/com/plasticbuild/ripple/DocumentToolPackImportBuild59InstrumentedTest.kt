package com.plasticbuild.ripple

import android.os.Bundle
import android.os.SystemClock
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/** Root stages only the pinned public tool ZIP in the QA cache. The production
 * importer creates its own verified archive/marker; this fixture never writes
 * installation state. All production leases close before production removal.
 * No browser execution, role/accessibility changes, preferences or documents.
 */
@RunWith(AndroidJUnit4::class)
class DocumentToolPackImportBuild59InstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext

    @Test fun realContentUriImportServesCanonicalAssetsAndRemovesOwnedPack(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assertEquals("Explicit root-owned QA import opt-in required", "qa59-physical-explicit",
            args.getString("documentToolPackImport"))
        assertEquals("true", args.getString("documentToolPackImported"))
        assertTrue(BuildConfig.DEBUG)
        assertEquals("com.plasticbuild.ripple.qa59", app.packageName)
        assertEquals("com.plasticbuild.ripple.qa59.test", instrumentation.context.packageName)
        assertEquals(135, BuildConfig.VERSION_CODE)
        assertEquals("Build 59", BuildConfig.VERSION_NAME)
        assertTrue("Requires the full document-capable QA build", CoreTestFeatures.documents)
        val id = requireNotNull(args.getString("documentToolPackFixtureId"))
        require(id.matches(Regex("b59-pack-r[1-9][0-9]*"))) { "Use a unique root-owned pack fixture ID" }
        val cache = app.cacheDir.canonicalFile
        val directory = File(File(cache, "document-pack-proof"), id)
        val source = File(directory, "source.zip")
        assertEquals(directory.absoluteFile, directory.canonicalFile)
        assertEquals(source.absoluteFile, source.canonicalFile)
        assertEquals(directory.canonicalFile, source.canonicalFile.parentFile)
        assertTrue("Root must stage the exact pinned ZIP before instrumentation", source.isFile)
        assertEquals(ZIP_BYTES, source.length())
        assertEquals(ZIP_SHA256, sha256(source))
        assertEquals(ZIP_BYTES, DocumentToolPack.expectedBytes(app))
        val spec = app.assets.open("document-tools-pack.json").bufferedReader().use { JSONObject(it.readText()) }
        assertEquals(ZIP_SHA256, spec.getString("zipSha256"))
        assertEquals(ZIP_BYTES, spec.getLong("zipBytes"))
        // Android's /data/user/0 and /data/data roots may alias legitimately.
        // Canonicalize the framework parent before checking our owned child.
        val noBackup = app.noBackupFilesDir.canonicalFile
        val store = File(noBackup, "document-tools")
        assertEquals("Refuse redirected pack storage", store.absoluteFile, store.canonicalFile)
        assertEquals("Pack storage must remain within QA no-backup storage", noBackup, store.canonicalFile.parentFile)
        assertFalse("Never replace a previously installed pack", DocumentToolPack.installed(app))
        assertEquals("Never remove existing pack data", 0L, DocumentToolPack.storedBytes(app))
        assertTrue("Only an empty production lock may already exist", store.listFiles().orEmpty().all {
            it.name == "pack.lock" && it.isFile && it.length() == 0L && it.absoluteFile == it.canonicalFile
        })
        assertFalse(AssistantPdfJobs.hasActiveJob())
        assertFalse(GeckoDocumentRuntime.ownership.occupied)
        val preferences = app.getSharedPreferences("circle_custom", 0).all.toMap()
        val sourceModified = source.lastModified()
        val evidence = JSONObject().put("selector", "realContentUriImportServesCanonicalAssetsAndRemovesOwnedPack")
            .put("passed", false).put("sourceSha256", ZIP_SHA256).put("sourceBytes", ZIP_BYTES)
            .put("sourceFixtureId", id).put("productionImporter", true).put("contentUri", true)
            .put("browserEngineExecuted", false).put("conversionRuntimeQualified", false)
            .put("fullCatalogQualified", false).put("strictOfflineQualified", false)
        var attempted = false
        var bodyPassed = false
        var failure: Throwable? = null
        try {
            val uri = FileProvider.getUriForFile(app, app.packageName + ".fileprovider", source)
            assertEquals("content", uri.scheme)
            var progressBytes = 0L
            var progressTotal = 0L
            val start = SystemClock.elapsedRealtime()
            attempted = true
            DocumentToolPack.install(app, uri, DocumentToolPackImport()) { done, total ->
                assertTrue("Import progress must be monotonic and bounded", done in progressBytes..ZIP_BYTES)
                assertEquals(ZIP_BYTES, total)
                progressBytes = done
                progressTotal = total
            }
            assertTrue(DocumentToolPack.installed(app))
            assertEquals(ZIP_BYTES, progressBytes)
            assertEquals(ZIP_BYTES, progressTotal)
            assertTrue(DocumentToolPack.storedBytes(app) > ZIP_BYTES)
            evidence.put("importElapsedMs", SystemClock.elapsedRealtime() - start)
                .put("installedVerified", true).put("importProgressBytes", progressBytes)
                .put("storedBytesInstalled", DocumentToolPack.storedBytes(app))

            // Reuse the existing assertions directly: these helpers have no JUnit
            // rules or UI lifecycle and own/close every HTTP server and stream.
            val shared = OfflinePdfSharedAssetsInstrumentedTest()
            try {
                shared.requireExplicitImportedDocumentPack()
                shared.everySharedUrlServesTheExactCanonicalBytesAndOriginalHttpContract()
                shared.onlyApprovedCpdfAlternatesAreOmittedAndOfflineCatalogAndNoticesRemainExact()
            } finally { shared.releaseImportedDocumentPack() }
            val sharedManifest = app.assets.open("offline-pdf/ripple-shared-assets.json").bufferedReader()
                .use { JSONObject(it.readText()) }
            evidence.put("sharedAliasGetHeadPairsVerified", sharedManifest.getJSONArray("aliases").length())
                .put("retainedAssetHashesVerified", sharedManifest.getJSONArray("retainedProof").length())
                .put("omittedAlternatesVerified", sharedManifest.getJSONArray("omitOnly").length())
            val viewer = ModernPdfViewerAssetsInstrumentedTest()
            try {
                viewer.requireExplicitImportedDocumentPack()
                viewer.actualModernViewerDefaultsResolveToPackagedCmapsFontsIccAndWasm()
            } finally { viewer.releaseImportedDocumentPack() }
            evidence.put("modernViewerDefaultAssetsVerified", 4)
                .put("canonicalLoopbackBytesVerified", true)
            bodyPassed = true
        } catch (error: Throwable) {
            failure = error
            evidence.put("error", error.toString())
        } finally {
            try {
                if (attempted) DocumentToolPack.remove(app)
                assertFalse(DocumentToolPack.installed(app))
                assertEquals(0L, DocumentToolPack.storedBytes(app))
                assertEquals(ZIP_BYTES, source.length())
                assertEquals(sourceModified, source.lastModified())
                assertEquals(ZIP_SHA256, sha256(source))
                assertEquals("Import must not change QA settings", preferences, app.getSharedPreferences("circle_custom", 0).all)
                evidence.put("productionRemovalVerified", true).put("storedBytesAfterRemoval", 0L)
                    .put("sourceUnchanged", true).put("preferencesUnchanged", true)
            } catch (cleanup: Throwable) {
                evidence.put("cleanupError", cleanup.toString())
                if (failure == null) failure = cleanup else failure?.addSuppressed(cleanup)
            }
            evidence.put("passed", bodyPassed && failure == null)
            instrumentation.sendStatus(0, Bundle().apply { putString("documentToolPackProof", evidence.toString()) })
        }
        failure?.let { throw it }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private companion object {
        const val ZIP_BYTES = 221234797L
        const val ZIP_SHA256 = "30cb660782a4efef48bd56228a80601c7d7ff048c94226bbb96ee41d3c32b9a8"
    }
}
