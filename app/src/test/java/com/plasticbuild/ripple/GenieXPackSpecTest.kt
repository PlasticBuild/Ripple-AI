package com.plasticbuild.ripple

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class GenieXPackSpecTest {
    private fun fixture() = JSONObject(requireNotNull(javaClass.getResourceAsStream("/geniex-runtime.json"))
        .bufferedReader(Charsets.US_ASCII).use { it.readText() })
    @Test fun officialInventoryHasOnlyFlatUniquePinnedArm64Libraries() {
        val spec = GenieXPackSpec.parse(fixture())
        assertEquals(51,spec.entries.size)
        assertEquals(217_300_164L,spec.expandedBytes)
        assertTrue(spec.entries.any { it.name=="libgeniex_plugin_llama_cpp.so" })
    }
    @Test fun anotherArchiveVersionOrRedirectTargetCannotBeSubstituted() {
        for ((key,value) in listOf("version" to "0.3.1","abi" to "x86_64","archiveSha256" to "0".repeat(64),
            "downloadUrl" to "https://example.invalid/runtime.aar"))
            assertThrows(IllegalArgumentException::class.java) { GenieXPackSpec.parse(fixture().put(key,value)) }
    }
    @Test fun pathsDuplicatesAndUnpinnedMembersAreRejected() {
        for (name in listOf("../libgeniex.so","lib../../secret.so","dir/libgeniex.so","libwith space.so")) {
            val json=fixture(); json.getJSONArray("entries").getJSONObject(0).put("name",name)
            assertThrows(IllegalArgumentException::class.java) { GenieXPackSpec.parse(json) }
        }
        val duplicate=fixture(); val rows=duplicate.getJSONArray("entries")
        rows.getJSONObject(1).put("name",rows.getJSONObject(0).getString("name"))
        assertThrows(IllegalArgumentException::class.java) { GenieXPackSpec.parse(duplicate) }
        val extra=fixture().put("unexpected","ignored")
        assertThrows(IllegalArgumentException::class.java) { GenieXPackSpec.parse(extra) }
    }
    @Test fun corruptLengthsAndDigestsCannotCreateAnUnboundedExtraction() {
        for (size in listOf(-1L,0L,Long.MAX_VALUE)) {
            val json=fixture(); json.getJSONArray("entries").getJSONObject(0).put("bytes",size)
            assertThrows(IllegalArgumentException::class.java) { GenieXPackSpec.parse(json) }
        }
        val malformed=fixture(); malformed.getJSONArray("entries").getJSONObject(0).put("sha256","future")
        assertThrows(IllegalArgumentException::class.java) { GenieXPackSpec.parse(malformed) }
        val wrongTotal=fixture(); val first=wrongTotal.getJSONArray("entries").getJSONObject(0)
        first.put("bytes",first.getLong("bytes")+1)
        assertThrows(IllegalArgumentException::class.java) { GenieXPackSpec.parse(wrongTotal) }
    }
}
