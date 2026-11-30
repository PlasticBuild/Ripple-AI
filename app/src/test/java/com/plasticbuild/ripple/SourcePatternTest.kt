package com.plasticbuild.ripple

import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [SourcePatternTest.AtomicRenameShadow::class])
class SourcePatternTest {
    /** Preserve the real API 35 AtomicFile lifecycle; adapt only Linux replace-rename on Windows. */
    @Implements(AtomicFile::class, minSdk = 35, maxSdk = 35, callThroughByDefault = true)
    class AtomicRenameShadow {
        companion object {
            @JvmStatic
            @Implementation(minSdk = 35, maxSdk = 35)
            fun rename(source: File, target: File) {
                if (target.isDirectory && !target.delete()) Log.e("AtomicFile", "Failed to delete file which is a directory $target")
                try { Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
                catch (failure: IOException) { Log.e("AtomicFile", "Failed to rename $source to $target", failure) }
            }
        }
    }

    private val app get() = RuntimeEnvironment.getApplication()
    private fun manifest(version: Long = 1, selector: String = "#newLogo") =
        """{"schema":1,"version":$version,"rules":[{"provider":"google","selector":"$selector","kind":"logo"}]}""".toByteArray()
    private fun rejected(block: () -> Unit) { try { block(); fail("Accepted invalid pattern data") } catch (_: Exception) {} }
    @Before fun reset() { SourcePatternUpdater.reset(app); SourcePatternUpdater.configure(app, "") }

    @Test fun acceptsOnlyVersionedDataWithLimitedProviderAndKinds() {
        val parsed = SourcePatternSchema.parse(manifest())
        assertEquals(1L, parsed.version)
        assertEquals(SourcePatternRule("google", "#newLogo", "logo"), parsed.rules.single())
        assertEquals(parsed, SourcePatternSchema.parse(parsed.json().toString().toByteArray()))
        listOf("\"schema\":2", "\"schema\":\"1\"", "\"version\":1.5", "\"version\":\"1\"",
            "\"provider\":\"foreign\"", "\"kind\":\"navigate\"").forEach { replacement ->
            val field = replacement.substringBefore(':')
            val input = String(manifest()).replace(Regex("${Regex.escape(field)}:[^,}]+"), replacement)
            rejected { SourcePatternSchema.parse(input.toByteArray()) }
        }
        rejected { SourcePatternSchema.parse(String(manifest()).replace("\"schema\":1", "\"script\":\"alert(1)\",\"schema\":1").toByteArray()) }
        rejected { SourcePatternSchema.parse(manifest(), 1) }
        rejected { SourcePatternSchema.parse(manifest(0)) }
    }
    @Test fun rejectsGlobalAncestorControlAndExecutableSelectors() {
        listOf("*", "body", "#root", ".container", "#search", "#b_results", "#captcha", ".login", ".result-card",
            "#newLogo img", "#newLogo>svg", "#newLogo,.anything", "#newLogo:has(input)", "[id=newLogo]", ".form-control",
            ".input", "#editor", ".tab-item", "#" + "a".repeat(64)).forEach { name ->
            assertFalse(name, SourcePatternSchema.validSelector(name))
        }
        assertTrue(SourcePatternSchema.validSelector("#updatedBrand42"))
        assertTrue(SourcePatternSchema.validSelector(".opaqueMenu_12"))
    }
    @Test fun boundsBytesNestingRulesUtf8AndTrailingContent() {
        rejected { SourcePatternSchema.parse(ByteArray(SourcePatternSchema.MAX_BYTES + 1)) }
        rejected { SourcePatternSchema.parse("[".repeat(1000).toByteArray()) }
        rejected { SourcePatternSchema.parse(byteArrayOf(0xc3.toByte(), 0x28)) }
        rejected { SourcePatternSchema.parse(manifest() + "{}".toByteArray()) }
        val rules = (0..SourcePatternSchema.MAX_RULES).joinToString(",") { """{"provider":"bing","selector":".opaque$it","kind":"menu"}""" }
        rejected { SourcePatternSchema.parse("""{"schema":1,"version":1,"rules":[$rules]}""".toByteArray()) }
    }
    @Test fun storeValidationAndRollbackPreserveCompletePriorBytes() {
        val file = File(app.noBackupFilesDir, "isolated-pattern-store.json")
        val store = SourcePatternStore(file); store.reset()
        store.install(manifest(), 100)
        val before = file.readBytes()
        rejected { store.install(manifest(1, "#badControl"), 200) }
        rejected { store.install(manifest(2, "#search"), 200) }
        assertArrayEquals(before, file.readBytes())
        assertEquals(100L, store.read()!!.updatedAt)
        store.install(manifest(2, "#newBrand"), 200)
        assertEquals(2L, SourcePatternStore(file).read()!!.manifest.version)
        store.reset(); assertNull(store.read())
    }
    @Test fun manualUpdateFailureAndResetHaveNoAutomaticNetworkOrDefaultFeed() = runBlocking {
        assertEquals("", SourcePatternUpdater.refresh(app).feedUrl)
        assertTrue(SourcePatternUpdater.state.value.usingBundled)
        var fetches = 0
        SourcePatternUpdater.check(app) { fetches++; manifest() }
        assertEquals(0, fetches)
        SourcePatternUpdater.configure(app, "https://maintainer.example.invalid/rules.json")
        val installed = SourcePatternUpdater.check(app) { fetches++; manifest() }
        assertFalse(installed.usingBundled); assertEquals(1L, installed.version)
        assertNotNull(installed.lastUpdateMillis)
        val before = SourcePatternUpdater.manifest(app)
        val invalid = SourcePatternUpdater.check(app) { manifest(2, "#search") }
        assertNotNull(invalid.error); assertEquals(before, SourcePatternUpdater.manifest(app))
        val networkFailure = SourcePatternUpdater.check(app) { throw java.io.IOException("Synthetic unavailable feed") }
        assertEquals(1L, networkFailure.version); assertNotNull(networkFailure.error)
        val restored = SourcePatternUpdater.reset(app)
        assertEquals(0L, restored.version); assertTrue(restored.usingBundled)
        assertEquals("https://maintainer.example.invalid/rules.json", restored.feedUrl)
        assertNull(restored.lastUpdateMillis); assertNull(restored.error)
        assertEquals(1, fetches)
    }
    @Test fun cancellationAndConcurrentConfigureResetCannotCommitStaleFeed() = runBlocking {
        SourcePatternUpdater.configure(app, "https://maintainer.example.invalid/old.json")
        val entered = CompletableDeferred<Unit>()
        val job = launch { SourcePatternUpdater.check(app) { entered.complete(Unit); awaitCancellation() } }
        entered.await(); assertTrue(SourcePatternUpdater.state.value.busy)
        rejected { SourcePatternUpdater.configure(app, "https://maintainer.example.invalid/new.json") }
        rejected { SourcePatternUpdater.reset(app) }
        assertEquals("https://maintainer.example.invalid/old.json", SourcePatternUpdater.state.value.feedUrl)
        job.cancelAndJoin()
        assertFalse(SourcePatternUpdater.state.value.busy)
        assertTrue(SourcePatternUpdater.manifest(app).rules.isEmpty())
        SourcePatternUpdater.configure(app, "https://maintainer.example.invalid/new.json")
        assertEquals(1L, SourcePatternUpdater.check(app) { manifest() }.version)
    }
    @Test fun pageCallbacksUseCachedDataUntilExplicitUpdateOrReset() = runBlocking {
        SourcePatternUpdater.configure(app, "https://maintainer.example.invalid/rules.json")
        SourcePatternUpdater.check(app) { manifest() }
        val file = File(app.noBackupFilesDir, "source-patterns/rules.json")
        val bytes = file.readBytes()
        file.writeText("broken")
        repeat(20) { assertEquals("#newLogo", SourcePatternUpdater.manifest(app).rules.single().selector) }
        file.writeBytes(bytes)
        SourcePatternUpdater.reset(app)
        assertTrue(SourcePatternUpdater.manifest(app).rules.isEmpty())
    }
    @Test fun unchangedFeedIsCurrentWithoutRewritingTimestampButChangedSameVersionFails() = runBlocking {
        SourcePatternUpdater.configure(app, "https://maintainer.example.invalid/rules.json")
        val first = SourcePatternUpdater.check(app) { manifest() }
        val file = File(app.noBackupFilesDir, "source-patterns/rules.json")
        val before = file.readBytes()
        assertNotNull(SourcePatternUpdater.check(app) { throw java.io.IOException("Synthetic failure") }.error)
        val current = SourcePatternUpdater.check(app) { manifest() }
        assertNull(current.error)
        assertEquals(first.lastUpdateMillis, current.lastUpdateMillis)
        assertArrayEquals(before, file.readBytes())
        val changed = SourcePatternUpdater.check(app) { manifest(1, "#changedLogo") }
        assertNotNull(changed.error); assertEquals(first.lastUpdateMillis, changed.lastUpdateMillis)
        assertArrayEquals(before, file.readBytes())
    }
}
