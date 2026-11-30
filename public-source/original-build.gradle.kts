// Original project: AKS-Labs, GPL-3.0-or-later. Custom source reconstruction from v28.
import java.security.MessageDigest
import java.io.File
import java.util.zip.ZipFile
import com.android.build.api.artifact.SingleArtifact
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.tasks.*
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val coreTestBuild = providers.gradleProperty("coreTestBuild").orNull?.let {
    require(it == "true" || it == "false") { "coreTestBuild must be true or false" }
    it.toBoolean()
} ?: false
// Opt-in official LiteRT-LM app-UID proof. Default false: no probe source.
// When true, only the instrumentation (androidTest) APK gains the probe sources. The 0.18.0 SDK
// is now an app-wide dependency, so both APKs compile and run on the same aligned versions.
val rippleLiteRtProbe = providers.gradleProperty("rippleLiteRtProbe").orNull?.let {
    require(it == "true" || it == "false") { "rippleLiteRtProbe must be true or false" }
    it.toBoolean()
} ?: false
// GenieX NPU is not runtime-qualified. GENIEX_ENABLED is false for ordinary debug/QA and always for release;
// an explicit -PrippleGenieX=true opts a debug build in for investigation only. Static GenieX receipts are unchanged.
val rippleGenieX = providers.gradleProperty("rippleGenieX").orNull?.let {
    require(it == "true" || it == "false") { "rippleGenieX must be true or false" }
    it.toBoolean()
} ?: false

android {
    namespace = "com.plasticbuild.ripple"
    compileSdk = 37
    compileSdkMinor = 1
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "com.plasticbuild.ripple"
        minSdk = 29
        targetSdk = 36
        versionCode = 137
        versionName = "Build 60"
        buildConfigField("boolean", "CORE_TEST_BUILD", coreTestBuild.toString())
        manifestPlaceholders["documentsEnabled"] = (!coreTestBuild).toString()
        testInstrumentationRunner = if (providers.gradleProperty("rippleUsageRunner").orNull == "true")
            "com.plasticbuild.ripple.RippleUsageRunner" else "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += if (providers.gradleProperty("ctsEmulatorAbi").orNull == "true") "x86_64" else "arm64-v8a" }
    }
    signingConfigs {
        create("custom") {
            val path = providers.environmentVariable("CIRCLE_KEYSTORE_FILE").orNull
            if (path != null) {
                storeFile = file(path)
                storePassword = providers.environmentVariable("CIRCLE_KEYSTORE_PASSWORD").orNull
                keyAlias = providers.environmentVariable("CIRCLE_KEY_ALIAS").orElse("circle-custom").get()
                keyPassword = storePassword
            }
        }
    }
    buildTypes {
        debug {
            // Opt-in QA exercises full R8 on the supplied debug-source-set x86 runtime.
            // AGP disables optimization and obfuscation for debuggable builds.
            // Ordinary debug retains diagnostics for the activation release gate.
            val optimizedDebug = providers.gradleProperty("rippleMinifyDebug").orNull == "true"
            buildConfigField("boolean", "GENIEX_ENABLED", rippleGenieX.toString())
            isDebuggable = !optimizedDebug
            isMinifyEnabled = optimizedDebug
            isShrinkResources = optimizedDebug
            if (optimizedDebug) {
                proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro", "geniex-keep.pro", "litertlm-keep.pro", "optimized-test-target-proguard-rules.pro")
                testProguardFiles("test-proguard-rules.pro")
            }
            if (providers.environmentVariable("CIRCLE_KEYSTORE_FILE").isPresent) signingConfig = signingConfigs.getByName("custom")
        }
        release {
            buildConfigField("boolean", "GENIEX_ENABLED", "false")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro", "geniex-keep.pro", "litertlm-keep.pro")
            if (providers.environmentVariable("CIRCLE_KEYSTORE_FILE").isPresent) signingConfig = signingConfigs.getByName("custom")
        }
    }
    // Root-staged pinned LiteRT-LM NPU runtime (minimal QNN set) and its unaltered notices.
    // arm64-v8a only; abiFilters drop it from emulator builds. verifyLiteRtNpuRuntime checks the exact files.
    sourceSets.getByName("main").jniLibs.srcDir("src/litertNpu/jniLibs")
    sourceSets.getByName("main").assets.srcDir("src/litertNpu/assets")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    testOptions { unitTests.isIncludeAndroidResources = true }
    packaging {
        jniLibs.useLegacyPackaging = true
        // Build 57 runs local text/vision in Rust. Retain the old control binary
        // in source/evidence, but never put its C++ inference engine in the APK.
        jniLibs.excludes += "**/libripple_vision.so"
        // Pinned Qualcomm runtime bytes are packaged exactly; the worker verifies their SHA-256 before use.
        jniLibs.keepDebugSymbols += listOf("**/libQnn*.so", "**/libLiteRtDispatch_Qualcomm.so")
        // The NPU provider never runs on the x86_64 emulator; omit the SDK's 26 MB x86_64 JNI there.
        if (providers.gradleProperty("ctsEmulatorAbi").orNull == "true") jniLibs.excludes += "**/liblitertlm_jni.so"
    }
    androidResources {
        noCompress += listOf("tflite", "tflite.jpg", "binarypb", "bin")
        // Scoped dependency notice directories begin with '_'. Retain those assets
        // while preserving Android's other default VCS/hidden/backup exclusions.
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~" +
            if (coreTestBuild) ":!offline-pdf:!document-gate:document-tools-pack.json" else ""
    }
    dependenciesInfo { includeInApk = false; includeInBundle = false }
    if (rippleLiteRtProbe) {
        sourceSets.getByName("androidTest").java.srcDir("src/litertProbe/java")
        // Optional root-verified Qualcomm fixtures in the test APK's linker namespace.
        // This never supplies JNI to the main app or to default builds.
        providers.gradleProperty("rippleLiteRtProbeJniDir").orNull?.let { path ->
            require(file(path).isDirectory) { "Missing LiteRT test JNI input directory" }
            sourceSets.getByName("androidTest").jniLibs.srcDir(path)
            packaging.jniLibs.keepDebugSymbols += listOf("**/libQnn*.so", "**/libLiteRtDispatch_Qualcomm.so")
        }
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

// Models are optional; the selected Rust inference ABI is mandatory.
tasks.register("verifyLocalVisionRuntime") {
    doLast {
        val emulator = providers.gradleProperty("ctsEmulatorAbi").orNull == "true"
        val library = file(if (emulator) "src/debug/jniLibs/x86_64/libripple_inference.so" else "src/main/jniLibs/arm64-v8a/libripple_inference.so")
        check(library.isFile && library.length() > 0) { "Build 57 Rust inference ABI is missing. Build and verify libripple_inference.so; the prior C++ engine cannot satisfy this gate." }
    }
}
tasks.named("preBuild").configure { dependsOn("verifyLocalVisionRuntime") }

fun verifyRustInferenceProof(release: Boolean) {
    val abi = if (providers.gradleProperty("ctsEmulatorAbi").orNull == "true") "x86_64" else "arm64-v8a"
    val proofFile = rootProject.file("build/rust-inference-verification-$abi.json")
    check(proofFile.isFile) { "Run scripts/verify-build57-rust-inference.ps1 for $abi after installing the actual linked Rust library." }
    val proof = groovy.json.JsonSlurper().parse(proofFile) as Map<*, *>
    check(proof["schema"] == 1 && proof["build"] == 57 && proof["passed"] == true && proof["abi"] == abi && proof["wireAbi"] == 2)
    if (release) check(proof["releaseOptimized"] == true && proof["runtimeTested"] == true) {
        "Release packaging requires an optimized Rust native build and recorded real-model runtime validation. Development binaries are not release artifacts."
    }
    val rows = (proof["inputs"] as? List<*>)?.map { it as Map<*, *> }
        ?: error("Missing Rust inference input proof")
    val libraryPath = if (abi == "x86_64") "app/src/debug/jniLibs/x86_64/libripple_inference.so" else "app/src/main/jniLibs/arm64-v8a/libripple_inference.so"
    val required = setOf(libraryPath, "app/build.gradle.kts","app/geniex-keep.pro","app/litertlm-keep.pro","app/src/main/assets/local-backends/geniex-runtime.json", "app/src/main/AndroidManifest.xml",
            "scripts/verify-build57-rust-inference.ps1", "rust/inference-build/$abi.json",
            "app/src/main/java/com/plasticbuild/ripple/ui/LocalInferenceSettings.kt",
            "app/src/main/java/com/plasticbuild/ripple/ui/LocalAiSettings.kt","app/src/main/java/com/plasticbuild/ripple/ui/GenieXRuntimeSettings.kt") +
        listOf("RippleApplication", "LocalVisionRuntime","LocalAiRequestGate","RustInferenceTaskerService","LocalExperimentSession","LocalExperimentDiagnostics","LocalHeterogeneousExperiment","LocalModelPreparation","ModelChoiceMenus", "LocalModelManager", "ImportedLocalModels", "LocalInferencePreferences", "LocalComputePolicy", "SettingsSearch", "RustInferenceModelAssets", "RocketTokenizerAssets", "PinnedTextModelMetadata", "MiniCpm3MemoryBudget", "RustInferenceWorkerProtocol",
            "RustInferenceWorkerNative", "RustInferenceWorkerService", "RustInferenceWorkerModelPaths", "RustInferenceWorkerClient","RustInferenceNpuPolicy","CoreTestFeatures","RustInferenceWorkerNpuEngine","GenieXNativeBridge","GenieXRuntimePack","RustInferenceWorkerObservation","DebugDiagnostics","DiagnosticJournal","LiteRtNpuPolicy","LiteRtLmNpuEngine").map {
                "app/src/main/java/com/plasticbuild/ripple/$it.kt"
            }
    check(rows.size == required.size && rows.map { it["path"] }.toSet() == required) { "Incomplete Rust inference input proof" }
    rows.forEach { row ->
        val input = rootProject.file(row["path"].toString())
        check(input.isFile && input.length() == (row["bytes"] as Number).toLong()) { "Rust inference input changed: ${row["path"]}" }
        val digest = MessageDigest.getInstance("SHA-256")
        input.inputStream().use { stream ->
            val buffer = ByteArray(65536)
            while (true) { val n=stream.read(buffer); if(n<0) break; digest.update(buffer,0,n) }
        }
        check(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == row["sha256"]) {
            "Rust inference proof became stale: ${row["path"]}"
        }
    }
    check(proof["elf64"] == true && proof["alignment16K"] == true && proof["jniExportsPassed"] == true)
}
tasks.register("verifyBuild57RustInference") { doLast { verifyRustInferenceProof(false) } }
tasks.register("verifyBuild57RustRelease") { doLast { verifyRustInferenceProof(true) } }
tasks.named("preBuild").configure { dependsOn("verifyBuild57RustInference") }
tasks.configureEach {
    if (name == "mergeReleaseNativeLibs" || name == "packageRelease") dependsOn("verifyBuild57RustRelease")
}

// Optional Qualcomm SDK uses a separate Rust bridge and independent artifact proof.
fun verifyGenieXProof(release: Boolean) {
    if (providers.gradleProperty("ctsEmulatorAbi").orNull == "true") return
    val proofFile = rootProject.file("build/geniex-verification-arm64-v8a.json")
    check(proofFile.isFile) { "Run scripts/verify-build59-geniex.ps1 for the actual optional ARM64 bridge." }
    val proof = groovy.json.JsonSlurper().parse(proofFile) as Map<*, *>
    check(proof["schema"] == 1 && proof["build"] == 59 && proof["passed"] == true && proof["abi"] == "arm64-v8a")
    check(proof["elf64"] == true && proof["alignment16K"] == true && proof["jniExportsPassed"] == true && proof["releaseOptimized"] == true)
    if (release) check(proof["appRuntimeQualified"] == true) { "Optional NPU bridge requires recorded physical app lifecycle and generation validation before release." }
    val required = setOf("app/src/main/jniLibs/arm64-v8a/libripple_geniex.so", "rust/geniex-build/arm64-v8a.json",
        "app/build.gradle.kts", "app/geniex-keep.pro", "scripts/verify-build59-geniex.ps1",
        "app/src/main/java/com/plasticbuild/ripple/GenieXNativeBridge.kt") +
        listOf("Cargo.lock", "Cargo.toml", "src/android.rs", "src/bin/npu_probe.rs", "src/ffi.rs", "src/lib.rs", "src/policy.rs",
            "tests/abi_layout.c", "vendor/geniex.h", "vendor/LICENSE.GenieX", "vendor/NOTICE.GenieX").map { "rust/geniex/$it" }
    val rows = (proof["inputs"] as? List<*>)?.map { it as Map<*, *> } ?: error("Missing GenieX inputs")
    check(rows.size == required.size && rows.map { it["path"] }.toSet() == required) { "Incomplete GenieX proof" }
    rows.forEach { row ->
        val input = rootProject.file(row["path"].toString())
        check(input.isFile && input.length() == (row["bytes"] as Number).toLong()) { "GenieX input changed: ${row["path"]}" }
        val digest = MessageDigest.getInstance("SHA-256")
        input.inputStream().use { stream ->
            val buffer = ByteArray(65536)
            while (true) { val n = stream.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        check(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == row["sha256"]) { "Stale GenieX proof: ${row["path"]}" }
    }
}
// Official LiteRT-LM NPU runtime: exactly the root-proven minimal QNN set and its unaltered notices.
// The same pins are repeated in LiteRtNpuPolicy, which re-verifies the extracted files in the worker.
fun verifyLiteRtNpuRuntime() {
    if (providers.gradleProperty("ctsEmulatorAbi").orNull == "true") return
    fun sha(input: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        input.inputStream().use { stream ->
            val buffer = ByteArray(65536)
            while (true) { val n = stream.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    val pins = mapOf(
        "libLiteRtDispatch_Qualcomm.so" to (691_040L to "2b39ecf83cc15dd492a4cc0ac8d619582a6ff6a08950ee80625fa63b6c9cc445"),
        "libQnnHtp.so" to (3_786_064L to "a09b3af28342331b3ec9e57ecbe42bfe54a5fff37c4323ce5685c395ae3ee604"),
        "libQnnSystem.so" to (4_072_160L to "536201ed918f4066f9ef35671198c072faf9ef04af24545f5fae0fc79aa05baa"),
        "libQnnHtpV79Stub.so" to (771_928L to "2f61eb5be87b72878e7c2f66ec1967ce34abaa4e6ff25eadcef9212b958cbcbb"),
        "libQnnHtpV79Skel.so" to (12_038_356L to "a2e4f67567a6484b20de557809dd5c1f6dfe9af658a820cd351bcfa7a6b26777"))
    val directory = file("src/litertNpu/jniLibs/arm64-v8a")
    val staged = directory.listFiles()?.filter { it.isFile }?.map { it.name }?.toSet().orEmpty()
    check(staged == pins.keys) { "LiteRT-LM NPU runtime must be exactly the pinned minimal QNN set in $directory" }
    pins.forEach { (name, pin) ->
        val input = File(directory, name)
        check(input.length() == pin.first && sha(input) == pin.second) { "LiteRT-LM NPU runtime file changed: $name" }
    }
    val manifest = groovy.json.JsonSlurper().parse(file("src/litertNpu/runtime-manifest.json")) as Map<*, *>
    val nativeRows = (manifest["nativeFiles"] as? List<*>)?.map { it as Map<*, *> } ?: error("Missing LiteRT-LM native manifest rows")
    check(nativeRows.associate { it["file"] as String to ((it["bytes"] as Number).toLong() to it["sha256"] as String) } == pins) {
        "LiteRT-LM runtime manifest and build pins disagree"
    }
    val notices = (manifest["notices"] as? List<*>)?.map { it as Map<*, *> } ?: error("Missing LiteRT-LM notice rows")
    check(notices.isNotEmpty())
    notices.forEach { row ->
        val input = file("src/litertNpu/assets/licenses/${row["file"]}")
        check(input.isFile && input.length() == (row["bytes"] as Number).toLong() && sha(input) == row["sha256"]) {
            "LiteRT-LM notice is missing or altered: ${row["file"]}"
        }
    }
}
tasks.register("verifyLiteRtNpuRuntime") { doLast { verifyLiteRtNpuRuntime() } }
tasks.named("preBuild").configure { dependsOn("verifyLiteRtNpuRuntime") }

tasks.register("verifyBuild59GenieX") { doLast { verifyGenieXProof(false) } }
tasks.register("verifyBuild59GenieXRelease") { doLast { verifyGenieXProof(true) } }
tasks.named("preBuild").configure { dependsOn("verifyBuild59GenieX") }
// Release never packages GenieX (GENIEX_ENABLED=false, library excluded and asserted absent below), so its
// runtime-qualification gate no longer guards release packaging. The task and its receipt remain unchanged
// for a future qualified GenieX release; the static gate above still runs for every build.

tasks.register("verifyOfflineSpeechRuntime") {
    doLast {
        val emulator = providers.gradleProperty("ctsEmulatorAbi").orNull == "true"
        val library = file(if (emulator) "src/debug/jniLibs/x86_64/libripple_whisper.so" else "src/main/jniLibs/arm64-v8a/libripple_whisper.so")
        check(library.isFile && library.length() > 0) { "Build 56 JNI migration is not ready: rebuild offline speech with scripts/build-offline-speech.ps1; see docs/BUILD56_COMPATIBILITY.md" }
        val model = file("src/main/assets/speech/ggml-tiny.en-q5_1.bin")
        check(model.isFile && model.length() == 32_166_155L) { "Verified bundled English Whisper speech model is missing" }
        val digest = MessageDigest.getInstance("SHA-256")
        model.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        check(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == "c77c5766f1cef09b6b7d47f21b546cbddd4157886b3b5d6d4f709e91e66c7c2b") { "Bundled English Whisper model checksum does not match" }
    }
}
tasks.named("preBuild").configure { dependsOn("verifyOfflineSpeechRuntime") }

tasks.register("verifyBundledObjectDetector") {
    doLast {
        val expected = mapOf(
            "efficientdet-lite0-int8.tflite" to (4_563_519L to "2e04c53bfeac0ac2a30c057c7e2a777594ce39baaac35a92f74fb1e8c4fc4e0b"),
            "efficientdet-lite1-int8.tflite" to (6_077_535L to "183afa66aad648b0dc16519ae1f55646d9cd38d2b544b917a9ab1da320ebed75"),
            "efficientdet-lite2-int8.tflite" to (7_557_887L to "6fd32c84ab1eb0f7e7f3a7a20a20d7df1530daa8378728f7c79571096286bd52"),
        )
        expected.forEach { (name, metadata) ->
            val (bytes, checksum) = metadata
            val asset = file("src/main/assets/object-detection/$name")
            check(asset.isFile && asset.length() == bytes) { "Bundled object detector model is missing: $name" }
            val digest = MessageDigest.getInstance("SHA-256")
            asset.inputStream().use { input ->
                val bytes = ByteArray(64 * 1024)
                while (true) { val count = input.read(bytes); if (count < 0) break; digest.update(bytes, 0, count) }
            }
            check(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == checksum) { "Bundled object detector checksum does not match" }
        }
    }
}
tasks.named("preBuild").configure { dependsOn("verifyBundledObjectDetector") }

tasks.register("verifyQualityOcrModels") {
    doLast {
        val expected = mapOf(
            "eng.traineddata" to (15_400_601L to "8280aed0782fe27257a68ea10fe7ef324ca0f8d85bd2fd145d1c2b560bcb66ba"),
            "tur.traineddata" to (7_456_265L to "e0c3338dc17503dc7d335a507c9ae01b2b46cfd07561171e1e1ac55d85e8e438"),
        )
        expected.forEach { (name, metadata) ->
            val (bytes, checksum) = metadata
            val asset = file("src/main/assets/ocr-quality/$name")
            check(asset.isFile && asset.length() == bytes) { "Quality OCR model is missing: $name" }
            val digest = MessageDigest.getInstance("SHA-256")
            asset.inputStream().use { input ->
                val buffer = ByteArray(65536)
                while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
            }
            check(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == checksum) { "Quality OCR checksum does not match: $name" }
        }
    }
}
tasks.named("preBuild").configure { dependsOn("verifyQualityOcrModels") }

dependencies {
    // Exactly one official embedded-engine ABI; the emulator uses the x86_64 module.
    val geckoAbi = if (providers.gradleProperty("ctsEmulatorAbi").orNull == "true") "x86_64" else "arm64-v8a"
    implementation("org.mozilla.geckoview:geckoview-$geckoAbi:157.0.20261005135250")
    // Apache-2.0 Android PDFBox port; PDF edits stay on device and return real PDF files.
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    // Standalone bundled detector; no Play services download or always-resident vision runtime.
    implementation("com.google.ai.edge.litert:litert:1.4.2")
    // Official LiteRT-LM SDK for the Developer-only NPU provider. Used only inside the private :inference worker.
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.18.0")
    // One dex per APK: the main and :inference processes share these. Declared at the SDK's supported
    // versions (POM: coroutines 1.11.0, Gson 2.14.0); kotlin-reflect resolves transitively. No force/exclude.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // Same native map renderer used by Maps; no navigation engine or GPS service in Ripple.
    implementation("org.maplibre.gl:android-sdk:11.8.0")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.webkit:webkit:1.9.0")
    implementation("androidx.browser:browser:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.14.0")
    implementation("com.github.adaptech-cz.Tesseract4Android:tesseract4android:4.9.0")
    implementation("com.google.zxing:core:3.5.4")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:language-id:17.0.6")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.mlkit:text-recognition-devanagari:16.0.1")
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
    testImplementation(libs.junit)
    testImplementation("org.robolectric:robolectric:4.14.1")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    if (rippleLiteRtProbe) androidTestImplementation("com.google.ai.edge.litertlm:litertlm-android:0.18.0")
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

// Build56 has migrated vision/speech plus a mandatory Rust policy JNI bridge. Rebuild and run
// scripts/verify-build56-native-bridges.ps1 explicitly before any APK build.
tasks.register("verifyBuild56NativeBridges") {
    doLast {
        val report = file("../build/native-bridge-verification.json")
        check(report.isFile) { "Build56 native verification pending: rebuild vision/speech/Rust for both ABIs and run scripts/verify-build56-native-bridges.ps1." }
        val proof = groovy.json.JsonSlurper().parse(report) as Map<*, *>
        check(proof["schema"] == 1 && proof["passed"] == true && proof["rustWireAbi"] == 1) { "Native verification report did not pass" }
        val required = setOf(
            "app/src/main/jniLibs/arm64-v8a/libripple_vision.so",
            "app/src/debug/jniLibs/x86_64/libripple_vision.so",
            "app/src/main/jniLibs/arm64-v8a/libripple_whisper.so",
            "app/src/debug/jniLibs/x86_64/libripple_whisper.so",
            "app/src/main/jniLibs/arm64-v8a/libripple_core.so",
            "app/src/debug/jniLibs/x86_64/libripple_core.so",
        )
        val sources = setOf(
            "app/src/main/cpp/local_vision_jni.cpp",
            "app/src/main/cpp/whisper/whisper_jni.cpp",
            "app/src/main/java/com/plasticbuild/ripple/LocalVisionRuntime.kt",
            "app/src/main/java/com/plasticbuild/ripple/WhisperDictation.kt",
            "scripts/verify-build56-native-bridges.ps1",
            "app/build.gradle.kts",
            "scripts/build-rust-core.ps1",
            "app/src/main/cpp/rust_core/CMakeLists.txt",
            "app/src/main/cpp/rust_core/rust_core_jni.cpp",
            "app/src/main/java/com/plasticbuild/ripple/RustCoreNative.kt",
            "app/src/main/java/com/plasticbuild/ripple/LocalTaskRouter.kt",
            "app/src/main/java/com/plasticbuild/ripple/AutomaticTaskPlan.kt",
            "app/src/main/java/com/plasticbuild/ripple/ChatProviders.kt",
            "app/src/main/java/com/plasticbuild/ripple/AssistantToolInventory.kt",
            "rust/ripple-android/Cargo.toml",
            "rust/ripple-android/Cargo.lock",
            "rust/ripple-android/rust-toolchain.toml",
            "rust/ripple-android/src/lib.rs",
            "rust/ripple-core/Cargo.toml",
            "rust/ripple-core/Cargo.lock",
            "rust/ripple-core/rust-toolchain.toml",
            "rust/ripple-core/src/lib.rs",
            "rust/ripple-core/src/metadata.rs",
            "rust/ripple-core/src/routing.rs",
            "rust/ripple-core/src/privacy_policy.rs",
            "rust/ripple-core/src/image.rs",
            "rust/ripple-android/src/image.rs",
            "app/src/main/cpp/rust_core/image_kernels_jni.cpp",
            "app/src/main/java/com/plasticbuild/ripple/RustImageKernels.kt",
            "app/src/main/java/com/plasticbuild/ripple/AssistantImageUtilities.kt",
            "app/src/main/cpp/rust_core/scenario_jni.cpp",
            "app/src/main/java/com/plasticbuild/ripple/LocalScenarioNative.kt",
            "app/src/main/java/com/plasticbuild/ripple/LocalScenarioCoordinator.kt",
            "app/src/main/java/com/plasticbuild/ripple/LocalScenarioTool.kt",
            "rust/ripple-android/src/scenario.rs",
            "rust/ripple-scenarios/Cargo.toml",
            "rust/ripple-scenarios/Cargo.lock",
            "rust/ripple-scenarios/src/lib.rs",
        )
        fun checkRows(key: String, expected: Set<String>) {
            val rows = (proof[key] as? List<*>)?.map { it as Map<*, *> }
                ?: error("Missing native report rows: $key")
            check(rows.size == expected.size && rows.map { it["path"] }.toSet() == expected)
            for (row in rows) {
                val input = rootProject.file(row["path"].toString())
                check(input.isFile && input.length() == (row["bytes"] as Number).toLong())
                val digest = MessageDigest.getInstance("SHA-256")
                input.inputStream().use { stream ->
                    val buffer = ByteArray(65536)
                    while (true) { val n = stream.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                check(actual == row["sha256"]) { "Native verification became stale: ${row["path"]}" }
                if (key == "files") check(row["elf64"] == true && row["alignment16K"] == true && row["oldJniExportsAbsent"] == true)
            }
        }
        checkRows("files", required)
        checkRows("sources", sources)
    }
}
tasks.named("preBuild").configure { dependsOn("verifyBuild56NativeBridges") }

/** Filter the public ASSETS artifact, never the source/vendor tree. */
@CacheableTask
abstract class RippleOfflinePdfAssetsTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val mergedAssets: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val aliasManifest: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val runtimeAliases: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val documentPackManifest: RegularFileProperty

    @get:Input
    abstract val coreOnly: org.gradle.api.provider.Property<Boolean>

    @get:OutputDirectory
    abstract val packagedAssets: DirectoryProperty

    @get:Inject
    abstract val fileOperations: FileSystemOperations

    @TaskAction
    fun prepare() {
        val root = mergedAssets.get().asFile
        if (coreOnly.get()) {
            fileOperations.sync {
                from(mergedAssets)
                into(packagedAssets)
                exclude("offline-pdf", "offline-pdf/**", "document-gate", "document-gate/**", "document-tools-pack.json")
            }
            val output = packagedAssets.get().asFile
            check(listOf("offline-pdf", "document-gate", "document-tools-pack.json").none { output.resolve(it).exists() })
            return
        }
        check(root.resolve("offline-pdf/ripple-shared-assets.json").readBytes()
            .contentEquals(aliasManifest.get().asFile.readBytes())) { "Merged PDF alias manifest is stale" }
        val manifest = groovy.json.JsonSlurper().parse(aliasManifest.get().asFile) as Map<*, *>
        check(manifest["schema"] == 1) { "Unsupported shared PDF asset manifest" }
        fun rows(key: String) = (manifest[key] as List<*>).map { it as Map<*, *> }
        val aliases = rows("aliases")
        val omittedOnly = rows("omitOnly")
        val retained = rows("retainedProof")
        fun relative(value: Any?): String {
            val path = value as? String ?: error("Missing PDF asset path")
            check(path.isNotEmpty() && !path.startsWith('/') && !path.contains('\\') &&
                path.split('/').all { it.isNotEmpty() && it != "." && it != ".." } &&
                path.all { it.isLetterOrDigit() || it in "/._-@" }) { "Unsafe PDF asset path" }
            return path
        }
        val requests = aliases.map { relative(it["requestPath"]) }
        val canonicals = aliases.map { relative(it["canonicalSource"]) }
        val omitted = requests + omittedOnly.map { relative(it["path"]) }
        check(aliases.size == 188 && omittedOnly.size == 3 && omitted.toSet().size == omitted.size)
        check(canonicals.none { it in omitted }) { "Canonical PDF asset must remain packaged" }
        check(omittedOnly.map { it["path"] }.toSet() == setOf(
            "wasm/cpdf/coherentpdf.browser.js", "wasm/cpdf/coherentpdf.js", "wasm/cpdf/coherentpdf.min.js"))
        val generated = buildString {
            append("package com.plasticbuild.ripple\n\n")
            append("/** Exact byte-identical public bundle aliases; generated from ripple-shared-assets.json. */\n")
            append("internal object OfflinePdfSharedAssets {\n")
            append("    val sources: Map<String, String> = mapOf(\n")
            aliases.forEach { append("        \"").append(relative(it["requestPath"]))
                .append("\" to \"").append(relative(it["canonicalSource"])).append("\",\n") }
            append("    )\n}\n")
        }
        check(runtimeAliases.get().asFile.readText(Charsets.UTF_8) == generated) {
            "PDF aliases changed: regenerate OfflinePdfSharedAssets.kt from the manifest before packaging"
        }
        fun verify(path: String, row: Map<*, *>, directory: java.io.File = root) {
            val asset = directory.resolve("offline-pdf/$path")
            val bytes = (row["bytes"] as Number).toLong()
            val expected = row["sha256"] as String
            check(asset.isFile && asset.length() == bytes) { "Missing/changed shared PDF input: $path" }
            val digest = MessageDigest.getInstance("SHA-256")
            asset.inputStream().use { stream ->
                val buffer = ByteArray(65536)
                while (true) { val count = stream.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
            }
            check(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == expected) {
                "Shared PDF bytes differ: $path; refuse omission until both copies and manifest are updated"
            }
        }
        // A future dependency/font update cannot silently alias different bytes.
        aliases.forEach { verify(relative(it["requestPath"]), it); verify(relative(it["canonicalSource"]), it) }
        omittedOnly.forEach { verify(relative(it["path"]), it) }
        retained.forEach { verify(relative(it["path"]), it) }
        check(root.resolve("document-tools-pack.json").readBytes()
            .contentEquals(documentPackManifest.get().asFile.readBytes())) { "Merged document pack catalog is stale" }
        val pack = groovy.json.JsonSlurper().parse(documentPackManifest.get().asFile) as Map<*, *>
        check(pack["schema"] == 1 && (pack["zipBytes"] as Number).toLong() in 1L..600L * 1024 * 1024 &&
            (pack["zipSha256"] as String).matches(Regex("[a-f0-9]{64}"))) { "Invalid document pack catalog" }
        val thin = setOf("offline-pdf/assistant-pdf-tools.json", "offline-pdf/conversion/catalog.json", "offline-pdf/ripple-shared-assets.json")
        val packRows = (pack["entries"] as List<*>).map { it as Map<*, *> }
        check(packRows.size in 1..2500)
        val packPaths = packRows.map { row ->
            val path = relative(row["path"])
            check(path.startsWith("offline-pdf/") && path !in thin && path !in omitted.map { "offline-pdf/$it" })
            check((row["bytes"] as Number).toLong() in 0L..128L * 1024 * 1024 &&
                (row["sha256"] as String).matches(Regex("[a-f0-9]{64}")))
            verify(path.removePrefix("offline-pdf/"), row)
            path
        }
        check(packPaths == packPaths.sorted() && packPaths.toSet().size == packPaths.size)
        check(packRows.sumOf { (it["bytes"] as Number).toLong() } <= 512L * 1024 * 1024)
        val exclusions = omitted.map { "offline-pdf/$it" } + packPaths
        val actualPdfPaths = root.resolve("offline-pdf").walkTopDown().filter { it.isFile }
            .map { it.relativeTo(root).invariantSeparatorsPath }.toSet()
        check(actualPdfPaths == exclusions.toSet() + thin) { "Regenerate the document pack before packaging changed PDF assets" }
        fileOperations.sync {
            from(mergedAssets)
            into(packagedAssets)
            exclude(*exclusions.toTypedArray())
        }
        val output = packagedAssets.get().asFile
        check(exclusions.none { output.resolve(it).exists() }) { "Redundant PDF input remains in packaged assets" }
        check(thin.all { output.resolve(it).readBytes().contentEquals(root.resolve(it).readBytes()) }) { "Thin document catalogs changed during packaging" }
        check(output.resolve("offline-pdf").walkTopDown().filter { it.isFile }
            .map { it.relativeTo(output).invariantSeparatorsPath }.toSet() == thin) { "Heavy document engines remain in the base APK" }
    }
}

androidComponents.onVariants { variant ->
    val name = variant.name.replaceFirstChar { it.uppercaseChar() }
    val prepare = tasks.register<RippleOfflinePdfAssetsTask>("prepare${name}SharedPdfAssets") {
        coreOnly.set(coreTestBuild)
        aliasManifest.set(layout.projectDirectory.file("src/main/assets/offline-pdf/ripple-shared-assets.json"))
        runtimeAliases.set(layout.projectDirectory.file("src/main/java/com/plasticbuild/ripple/OfflinePdfSharedAssets.kt"))
        documentPackManifest.set(layout.projectDirectory.file("src/main/assets/document-tools-pack.json"))
    }
    variant.artifacts.use(prepare)
        .wiredWithDirectories(RippleOfflinePdfAssetsTask::mergedAssets, RippleOfflinePdfAssetsTask::packagedAssets)
        .toTransform(SingleArtifact.ASSETS)
}

// GenieX packaging follows GENIEX_ENABLED: its bridge is excluded unless this is an explicit -PrippleGenieX=true
// debug build, and every packaged APK is checked so a disabled build can never ship the library.
androidComponents.onVariants { variant ->
    val genieX = variant.buildType == "debug" && rippleGenieX
    if (!genieX) variant.packaging.jniLibs.excludes.add("**/libripple_geniex.so")
    val variantName = variant.name
    val taskSuffix = variantName.replaceFirstChar { it.uppercaseChar() }
    val apks = variant.artifacts.get(SingleArtifact.APK)
    val verify = tasks.register("verify${taskSuffix}GenieXPackaging") {
        inputs.files(apks)
        doLast {
            val packages = apks.get().asFile.walkTopDown().filter { it.isFile && it.name.endsWith(".apk") }.toList()
            check(packages.isNotEmpty()) { "No APK found to verify GenieX packaging for $variantName" }
            packages.forEach { apk ->
                ZipFile(apk).use { zip ->
                    val bridged = zip.entries().asSequence().any { it.name.startsWith("lib/") && it.name.endsWith("/libripple_geniex.so") }
                    check(genieX || !bridged) { "GenieX is disabled for $variantName, but ${apk.name} packages libripple_geniex.so" }
                }
            }
        }
    }
    tasks.matching { it.name == "package$taskSuffix" }.configureEach { finalizedBy(verify) }
}
