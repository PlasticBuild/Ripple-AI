package com.plasticbuild.ripple

import android.content.Context
import android.os.Build
import android.system.Os
import android.util.AtomicFile
import java.io.File
import org.json.JSONObject

/** Hash-verified debug-only R10/host transform; DSP extraction is private to this worker UID. */
internal object DirectHexagonRuntimePack {
    const val MANIFEST_SHA = "482b5c6e37b74686d488a091a44fe617073f69c8841b3edd2fb9209100e3f75d"
    private const val DSP = "libggml-htp-v79.so"
    private const val DSP_BYTES = 985960L
    private const val DSP_SHA = "905d6dc59eaaf278c48f368e8ec28f33a7d6c1a3a4499a22a6c8945f4d73be14"
    private val HOSTS = setOf("libggml-base.so", "libggml-cpu.so", "libggml-hexagon.so", "libggml-opencl.so",
        "libggml-rpc.so", "libggml.so", "libllama-common.so", "libllama.so", "libmtmd.so", "libripple_direct_hexagon.so")
    fun supportedDevice() = Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL == "SM8750" && "arm64-v8a" in Build.SUPPORTED_ABIS

    @Synchronized fun prepare(context: Context, current: () -> Unit) {
        DirectHexagonPolicy.requireEnabled()
        check(supportedDevice()) { "This direct Hexagon runtime is pinned to SM8750/v79 ARM64." }
        current()
        val manifest = context.assets.open("direct-hexagon/runtime.json").use { input ->
            val bytes = ByteArray(16 * 1024); var total = 0
            while (true) { current(); val count = input.read(bytes, total, bytes.size - total)
                if (count < 0) break; check(count > 0 && total + count < bytes.size); total += count }
            bytes.copyOf(total).also { bytes.fill(0) }
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(manifest)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        check(digest == MANIFEST_SHA)
        val json = try { JSONObject(RustInferenceWorkerProtocol.text(manifest)) } finally { manifest.fill(0) }
        check(json.getInt("schema") == 1 && json.getString("upstreamCommit") == DirectHexagonPolicy.COMMIT &&
            json.getString("wrapperRevision") == DirectHexagonPolicy.RUNTIME_REVISION && json.get("hardwareQualified") == false && json.getString("visionBackend") == "per-profile" && json.getString("resultContract") == DirectHexagonPolicy.RESULT_CONTRACT)
        val rows = json.getJSONArray("files"); check(rows.length() == HOSTS.size + 1)
        val native = File(context.applicationInfo.nativeLibraryDir).canonicalFile
        val seen = HashSet<String>()
        for (i in 0 until rows.length()) {
            current(); val row = rows.getJSONObject(i); val name = row.getString("name")
            check(seen.add(name))
            if (name == DSP) { check(row.getLong("bytes") == DSP_BYTES && row.getString("sha256") == DSP_SHA && row.getString("kind") == "dsp"); continue }
            check(name in HOSTS && row.getString("kind") == "host")
            val file = File(native, name)
            check(file == file.canonicalFile && file.isFile && file.length() == row.getLong("bytes"))
            check(DirectHexagonPolicy.sha(file, current) == row.getString("sha256")) { "Direct Hexagon runtime identity changed." }
        }
        check(seen == HOSTS + DSP)
        val root = File(context.noBackupFilesDir.canonicalFile, "direct-hexagon/$MANIFEST_SHA")
        check(root.isDirectory || root.mkdirs()); check(root == root.canonicalFile)
        val destination = File(root, DSP)
        check(destination == destination.canonicalFile)
        if (!destination.exists()) {
            val atomic = AtomicFile(destination); val output = atomic.startWrite()
            try {
                context.assets.open("direct-hexagon/$DSP").use { input ->
                    val buffer = ByteArray(64 * 1024); var total = 0L
                    try { while (true) { current(); val count = input.read(buffer); if (count < 0) break
                        total += count; check(total <= DSP_BYTES); output.write(buffer, 0, count) }
                    } finally { buffer.fill(0) }
                    check(total == DSP_BYTES)
                }
                current(); atomic.finishWrite(output)
            } catch (failure: Throwable) { atomic.failWrite(output); throw failure }
        }
        check(destination.isFile && destination.length() == DSP_BYTES && DirectHexagonPolicy.sha(destination, current) == DSP_SHA)
        current()
        // No inherited arbitrary DSP path or process-wide options from a different provider.
        Os.setenv("ADSP_LIBRARY_PATH", root.path, true)
        Os.unsetenv("GGML_HEXAGON_NHMX")
        current()
        // Native initialization occurs later, in open(), after every runtime/model check above.
    }
}
