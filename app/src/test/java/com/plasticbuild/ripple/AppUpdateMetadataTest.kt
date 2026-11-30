package com.plasticbuild.ripple

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AppUpdateMetadataTest {
    private val repo = AppUpdateRepository.DEFAULT
    private val sha = "a".repeat(64)

    private fun asset(name: String = "Ripple-build60-vc136.apk", size: Long = 1000, digest: Any? = "sha256:$sha",
        state: String = "uploaded", type: String = "application/vnd.android.package-archive",
        url: String = "https://github.com/PlasticBuild/Ripple-AI/releases/download/build60-vc136/$name") = JSONObject()
        .put("name", name).put("size", size).put("state", state).put("content_type", type)
        .put("browser_download_url", url).put("digest", digest ?: JSONObject.NULL)

    private fun release(id: Long = 7, tag: String = "build60-vc136", name: String = "Ripple Build 60",
        assets: List<JSONObject> = listOf(asset()), draft: Boolean = false, prerelease: Boolean = false,
        page: String = "https://github.com/PlasticBuild/Ripple-AI/releases/tag/$tag") = JSONObject()
        .put("id", id).put("tag_name", tag).put("name", name).put("draft", draft).put("prerelease", prerelease)
        .put("html_url", page).put("assets", JSONArray(assets))

    private fun select(vararg releases: JSONObject, installed: Long = 135) =
        AppUpdateMetadata.select(JSONArray(releases.toList()).toString(), repo, installed)

    @Test fun repositoryDefaultIsThePublicReleaseRepositoryAndInputIsStrict() {
        assertEquals("PlasticBuild/Ripple-AI", AppUpdateRepository.DEFAULT.slug)
        assertEquals(AppUpdateRepository("owner-1", "repo.name_2"), AppUpdateRepository.parse(" owner-1/repo.name_2 "))
        listOf("", "owner", "owner/repo/extra", "-owner/repo", "owner/..", "owner/repo?x", "https://github.com/a/b", "own er/repo")
            .forEach { assertNull(it, AppUpdateRepository.parse(it)) }
    }

    @Test fun versionHintIsExplicitAndUnambiguous() {
        assertEquals(136L, AppUpdateMetadata.versionHint("Ripple-build60-vc136.apk"))
        assertEquals(136L, AppUpdateMetadata.versionHint("VC136"))
        assertNull(AppUpdateMetadata.versionHint("build60"))
        assertNull(AppUpdateMetadata.versionHint("v1.36"))
        assertNull(AppUpdateMetadata.versionHint("abcvc136"))
        assertNull(AppUpdateMetadata.versionHint("vc136-vc137"))
        assertEquals(136L, AppUpdateMetadata.versionHint("vc136-vc136"))
    }

    @Test fun selectsTheHighestNewerPublishedApkWithItsDigest() {
        val picked = requireNotNull(select(release(), release(id = 8, tag = "build61-vc140", assets = listOf(asset("Ripple-build61-vc140.apk",
            url = "https://github.com/PlasticBuild/Ripple-AI/releases/download/build61-vc140/Ripple-build61-vc140.apk")))))
        assertEquals(140L, picked.versionCode); assertEquals(8L, picked.id)
        assertEquals(sha, picked.asset.sha256)
        assertEquals("Ripple Build 60", select(release())?.title)
        assertNull(select(release(), installed = 136))
        assertNull(select(release(), installed = 200))
    }

    @Test fun releaseTitleOrTagAloneCannotEstablishAnUpgrade() {
        // A newer-looking title without a declared versionCode is never offered.
        assertNull(select(release(tag = "v99", name = "Ripple 99 (newest!)", assets = listOf(asset("Ripple.apk",
            url = "https://github.com/PlasticBuild/Ripple-AI/releases/download/v99/Ripple.apk")))))
        // Tag and asset must agree when both declare one.
        assertNull(select(release(tag = "build60-vc137")))
        // Tag-only declaration is accepted as a hint; the APK must still prove it after download.
        assertEquals(137L, select(release(tag = "build60-vc137", assets = listOf(asset("Ripple.apk",
            url = "https://github.com/PlasticBuild/Ripple-AI/releases/download/build60-vc137/Ripple.apk"))))?.versionCode)
    }

    @Test fun draftsPrereleasesAndUnsafeOrAmbiguousAssetsAreSkipped() {
        assertNull(select(release(draft = true)))
        assertNull(select(release(prerelease = true)))
        assertNull(select(release(assets = listOf(asset(), asset("Ripple-other-vc136.apk",
            url = "https://github.com/PlasticBuild/Ripple-AI/releases/download/build60-vc136/Ripple-other-vc136.apk")))))
        assertNull(select(release(assets = emptyList())))
        assertNull(select(release(assets = listOf(asset(state = "starter")))))
        assertNull(select(release(assets = listOf(asset(type = "text/html")))))
        assertNull(select(release(assets = listOf(asset(size = 0)))))
        assertNull(select(release(assets = listOf(asset(size = AppUpdateMetadata.MAX_APK_BYTES + 1)))))
        assertNull(select(release(assets = listOf(asset(digest = "sha1:" + "a".repeat(40))))))
        assertNull(select(release(assets = listOf(asset(digest = "sha256:XYZ")))))
        listOf("http://github.com/PlasticBuild/Ripple-AI/releases/download/build60-vc136/Ripple-build60-vc136.apk",
            "https://github.com/Someone/Else/releases/download/build60-vc136/Ripple-build60-vc136.apk",
            "https://example.com/PlasticBuild/Ripple-AI/releases/download/build60-vc136/Ripple-build60-vc136.apk",
            "https://github.com/PlasticBuild/Ripple-AI/releases/download/build60-vc136/Ripple-build60-vc136.apk?x=1",
            "https://github.com/PlasticBuild/Ripple-AI/releases/download/../x/Ripple-build60-vc136.apk",
            "https://github.com/PlasticBuild/Ripple-AI/releases/download/build60-vc136/other.apk").forEach { url ->
            assertNull(url, select(release(assets = listOf(asset(url = url)))))
        }
        assertNull(select(release(page = "https://evil.example/PlasticBuild/Ripple-AI/releases/tag/x")))
        // Digest absent is allowed (signer and versionCode are still proven from the APK).
        assertNull(requireNotNull(select(release(assets = listOf(asset(digest = null))))).asset.sha256)
    }

    @Test fun malformedResponsesFailClosed() {
        assertThrows(IOException::class.java) { AppUpdateMetadata.select("{\"message\":\"Not Found\"}", repo, 135) }
        assertThrows(IOException::class.java) { AppUpdateMetadata.select("not json", repo, 135) }
        assertNull(AppUpdateMetadata.select("[1, \"x\", {}]", repo, 135))
    }
}
