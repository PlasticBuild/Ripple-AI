// Original project: AKS-Labs, GPL-3.0-or-later. Custom source reconstruction from v28.
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.security.MessageDigest
import java.io.File
import java.util.zip.ZipFile
import groovy.json.JsonSlurper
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

// Gradle exposes --tests and each filter argument in taskNames. They are not
// requested tasks and must not trip (or hide) a real release-task guard.
val rippleGradleTaskSelectors = buildList {
    var testFilter = false
    for (argument in gradle.startParameter.taskNames) when {
        testFilter -> testFilter = false
        argument == "--tests" -> testFilter = true
        argument.startsWith("--tests=") -> Unit
        else -> add(argument)
    }
}

// Root-bound production admission is separate from the isolated diagnostic switch.
val directQualification = JsonSlurper().parse(file("direct-hexagon-release-qualification.json")) as? Map<*, *>
    ?: error("Missing Direct release qualification object")
val directQualificationKeys = setOf("schema", "qualified", "singleCpuImageBudgetQualified", "runtimeManifestSha256",
    "nativeSha256", "testedQaSourceTreeSha256", "testedQaApkSha256", "all28AppAcceptanceSha256",
    "orcaPreparationAcceptanceSha256", "automaticBenchmarkAcceptanceSha256", "singleCpuImageAcceptanceSha256")
require(directQualification.keys == directQualificationKeys && directQualification["schema"] == 1 &&
    directQualification["qualified"] is Boolean && directQualification["singleCpuImageBudgetQualified"] is Boolean)
require(directQualification["nativeSha256"] == (if (directQualification["qualified"] == true)
    "67ac2f5addebb2065319b1f738cdcec538388280092138952abc33b4eb6d3f92" else
    "776b54579218eef555b54b6390318a4ad614cc6a8018ee4348c6bc604cd6db3f"))
val directReleaseQualified = directQualification["qualified"] == true
require(directQualification["runtimeManifestSha256"] == (if (directReleaseQualified)
    "482b5c6e37b74686d488a091a44fe617073f69c8841b3edd2fb9209100e3f75d" else
    "181354dbcc14030df8442778d78e3ff149450fc11ef480b58b6097c64e20b7c7"))
val directSingleImageBudgetQualified = directQualification["singleCpuImageBudgetQualified"] == true
if (directReleaseQualified) {
    listOf("testedQaSourceTreeSha256", "testedQaApkSha256", "all28AppAcceptanceSha256", "orcaPreparationAcceptanceSha256",
        "automaticBenchmarkAcceptanceSha256", "singleCpuImageAcceptanceSha256").forEach { key ->
        require((directQualification[key] as? String)?.matches(Regex("[a-f0-9]{64}")) == true) { "Unbound Direct release proof: $key" }
    }
}
require(!directSingleImageBudgetQualified || directReleaseQualified) { "Single-image budget requires qualified Direct release" }
if (rippleGradleTaskSelectors.any { it.substringAfterLast(':').contains("release", true) })
    require(directReleaseQualified) { "Direct final promotion is UNBOUND; root actual-app acceptance is required before release." }

// Independent llama.cpp Hexagon diagnostic build; it retains a separate package identity.
val rippleDirectHexagon = providers.gradleProperty("rippleDirectHexagon").orNull?.let {
    require(it == "true" || it == "false") { "rippleDirectHexagon must be true or false" }; it.toBoolean()
} ?: false
if (rippleDirectHexagon) {
    require(!coreTestBuild && !rippleGenieX && !rippleLiteRtProbe &&
        providers.gradleProperty("ctsEmulatorAbi").orNull != "true" &&
        providers.gradleProperty("rippleMinifyDebug").orNull != "true") { "Direct Hexagon requires an isolated ARM64 debuggable build." }
    require(rippleGradleTaskSelectors.none { it.substringAfterLast(':').contains("release", true) }) { "Direct Hexagon is debug-only and unqualified." }
}

// Isolated synthetic screen/blur regression tests. This flag never produces a release variant.
val rippleBuild62Qa = providers.gradleProperty("rippleBuild62Qa").orNull?.let {
    require(it == "true" || it == "false") { "rippleBuild62Qa must be true or false" }
    it.toBoolean()
} ?: false
if (rippleBuild62Qa) {
    require(!coreTestBuild && !rippleGenieX && !rippleLiteRtProbe &&
        providers.gradleProperty("ctsEmulatorAbi").orNull != "true" &&
        providers.gradleProperty("rippleMinifyDebug").orNull != "true") {
        "Build 62 QA requires the ordinary ARM64 debuggable app with native experiments disabled"
    }
    require(rippleGradleTaskSelectors.none { it.substringAfterLast(':').contains("release", ignoreCase = true) }) {
        "Build 62 QA cannot build a release task"
    }
}

// A separately installed synthetic fixture, never an update of the owner's app.
val rippleNpuQa = providers.gradleProperty("rippleNpuQa").orNull?.let {
    require(it == "true" || it == "false") { "rippleNpuQa must be true or false" }
    it.toBoolean()
} ?: false
require(!rippleNpuQa || rippleGenieX) { "Build 63 NPU QA requires explicit rippleGenieX=true" }
require(!rippleNpuQa || providers.gradleProperty("ctsEmulatorAbi").orNull != "true") {
    "Build 63 NPU QA requires the physical ARM64 runtime"
}
require(!rippleNpuQa || providers.gradleProperty("rippleMinifyDebug").orNull != "true") {
    "Build 63 NPU QA must remain debuggable for its explicit private fixture"
}
require(!rippleNpuQa || rippleGradleTaskSelectors.none { it.contains("release", ignoreCase = true) }) {
    "Build 63 NPU QA is debug-only"
}
require(!providers.gradleProperty("rippleGenieXProof").isPresent || rippleNpuQa) {
    "An external GenieX static proof is accepted only for isolated Build 63 QA"
}

require(!(rippleBuild62Qa && rippleNpuQa)) { "Choose one isolated QA variant" }

// Task-owned x86_64 emulator QA. Never an owner-app update or an NPU proof.
val ripplePerformanceQa = providers.gradleProperty("ripplePerformanceQa").orNull?.let {
    require(it == "true" || it == "false") { "ripplePerformanceQa must be true or false" }
    it.toBoolean()
} ?: false
if (ripplePerformanceQa) {
    require(!coreTestBuild && !rippleGenieX && !rippleNpuQa && !rippleBuild62Qa && !rippleLiteRtProbe &&
        providers.gradleProperty("ctsEmulatorAbi").orNull == "true" &&
        providers.gradleProperty("rippleMinifyDebug").orNull != "true") {
        "Performance QA requires the ordinary x86_64 debuggable emulator app with NPU experiments disabled"
    }
    require(rippleGradleTaskSelectors.none { it.substringAfterLast(':').contains("release", ignoreCase = true) }) {
        "Performance QA cannot build a release task"
    }
}


// Neutral coexistence suffix for on-device QA of the current tree without the
// original signing identity (a fresh package beside the owner app; no shared data).
// Debug-only; unlike the feature QA flags it changes nothing but the package id.
val rippleCoexistQa = providers.gradleProperty("rippleCoexistQa").orNull?.let {
    require(it.matches(Regex("[a-z][a-z0-9]{1,15}"))) { "rippleCoexistQa must be a short lowercase suffix" }
    it
}
if (rippleCoexistQa != null) {
    require(!coreTestBuild && !rippleBuild62Qa && !ripplePerformanceQa && !rippleDirectHexagon && !rippleNpuQa) {
        "Coexistence QA is the neutral variant; choose one QA suffix" }
    require(rippleGradleTaskSelectors.none { it.contains("release", ignoreCase = true) }) {
        "Coexistence QA is debug-only"
    }
}

// LOCUS is loaded only by the isolated worker. These checks prove packaging identity, not runtime quality.
val rippleLocusNative = providers.gradleProperty("rippleLocusNative").orNull?.let {
    require(it == "true" || it == "false") { "rippleLocusNative must be true or false" }; it.toBoolean()
} ?: false
val locusJniRoot = providers.gradleProperty("rippleLocusJniDir").orNull?.let { file(it) }
val locusNativeProof = providers.gradleProperty("rippleLocusNativeProof").orNull?.let { file(it) }
val locusNativeProofSha = providers.gradleProperty("rippleLocusNativeProofSha256").orNull
val locusDiagnosticCatalog = providers.gradleProperty("rippleLocusDiagnosticCatalog").orNull
val locusDiagnosticSources = providers.gradleProperty("rippleLocusDiagnosticSourceDir").orNull?.let { file(it) }
val locusDiagnosticManifest = locusDiagnosticSources?.parentFile?.resolve("AndroidManifest.xml")
if (locusDiagnosticCatalog != null) {
    require(locusDiagnosticCatalog.matches(Regex("[a-f0-9]{64}")) && rippleLocusNative)
    require(locusDiagnosticSources != null && locusDiagnosticManifest != null)
    require(!coreTestBuild && !rippleBuild62Qa && !ripplePerformanceQa && !rippleDirectHexagon && !rippleNpuQa &&
        rippleCoexistQa == null)
    require(rippleGradleTaskSelectors.none { it.contains("release", ignoreCase = true) }) {
        "The LOCUS diagnostic catalog supports only the private debug application"
    }
} else {
    require(locusDiagnosticSources == null) { "Diagnostic sources require the exact diagnostic catalog identity" }
}
// This portable record contains only hashes, relative source names and native identities.
// Private root BOUND/phone/hosting receipts remain outside the distributed source tree.
fun locusProductionQualification(): Map<*, *> {
    val record = file("locus-npu-production-qualification.json")
    require(record.isFile && !Files.isSymbolicLink(record.toPath()) && record.length() in 1..1048576)
    val q = JsonSlurper().parse(record) as Map<*, *>
    require(q["schema"] == 1 && q["scope"] == "locus-npu-production-source-binding" && q["sourceBindingQualified"] == true)
    require(q["catalogId"] == "e7a2634f2ee23505700f0b80c496e9acf91710d6497b5319a90e137869add389" &&
        q["preparationId"] == "e1e841c3b883b540a6da6993913fba4bca639ff3ab41fd0e043e2fd89389e197" &&
        (q["tensorBudgetBytes"] as Number).toLong() == 536870912L)
    val evidence = q["evidenceDigests"] as Map<*, *>
    require(evidence.keys == setOf("candidate", "activated", "bound", "nativeReady", "nativeResult", "nativeClosure", "physicalReview", "hostedPart01", "hostedPart02", "hostedPart03", "bridgePrepared"))
    evidence.values.forEach { require((it as String).matches(Regex("[a-f0-9]{64}")) && it.any { c -> c != '0' }) }
    val sources = q["sourceFiles"] as Map<*, *>
    require(sources.isNotEmpty())
    sources.forEach { (relative, digest) ->
        val name = relative as String
        require(!name.contains('\\') && !name.contains(':') && name.split('/').none { it.isEmpty() || it == "." || it == ".." })
        require(name.startsWith("rust/") || name.startsWith("app/") || name.startsWith("docs/"))
        val input = rootProject.file(name)
        require(input.isFile && input.canonicalFile.toPath().startsWith(rootProject.projectDir.canonicalFile.toPath()) &&
            !Files.isSymbolicLink(input.toPath()) && locusSha(input) == digest)
    }
    return q
}
fun verifyLocusCatalogState(metadata: Map<*, *>) {
    if (locusDiagnosticCatalog == null) {
        if (metadata["catalogEnabled"] == false) return // Existing ordinary disabled native proof remains valid.
        require(metadata["catalogEnabled"] == true)
        locusProductionQualification() // Actual late-bound source/native/hosted qualification required.
    } else {
        require(metadata["catalogEnabled"] == true && metadata["productionEnabled"] == false &&
            metadata["diagnosticCatalogId"] == locusDiagnosticCatalog)
    }
}
fun verifyLocusDiagnosticSources(proof: Map<*, *>) {
    if (locusDiagnosticCatalog == null) return
    val sources = proof["diagnosticSources"] as Map<*, *>
    val directory = requireNotNull(locusDiagnosticSources)
    require(directory.canonicalFile == directory.absoluteFile && directory.isDirectory &&
        sources["root"] == directory.absolutePath && !Files.isSymbolicLink(directory.toPath()))
    val marker = directory.resolve("source-manifest.json")
    val markerPin = sources["manifest"] as Map<*, *>
    require(markerPin["path"] == marker.absolutePath && marker.isFile &&
        marker.length() == (markerPin["bytes"] as Number).toLong() && locusSha(marker) == markerPin["sha256"])
    val sourceManifest = JsonSlurper().parse(marker) as Map<*, *>
    require(sourceManifest["schema"] == 1 && sourceManifest["catalogId"] == locusDiagnosticCatalog)
    val files = sourceManifest["files"] as Map<*, *>
    require(files.isNotEmpty())
    files.forEach { (relative, hash) ->
        val name = relative as String
        require(!name.contains('\\') && !name.contains(':') && name.split('/').none { it.isEmpty() || it == "." || it == ".." })
        require(name.endsWith(".kt") || name.endsWith(".java"))
        val source = directory.resolve(name)
        require(source.canonicalFile == source.absoluteFile && source.isFile && locusSha(source) == hash)
    }
    val actual = directory.walkTopDown().onEnter { require(!Files.isSymbolicLink(it.toPath())); true }
        .filter { require(!Files.isSymbolicLink(it.toPath())); it.isFile }
        .map { it.relativeTo(directory).invariantSeparatorsPath }.toSet()
    require(actual == files.keys.toSet() + "source-manifest.json")
    val manifest = requireNotNull(locusDiagnosticManifest)
    val manifestPin = proof["diagnosticManifest"] as Map<*, *>
    require(manifest.canonicalFile == manifest.absoluteFile && !Files.isSymbolicLink(manifest.toPath()) &&
        manifestPin["path"] == manifest.absolutePath && manifest.isFile &&
        manifest.length() == (manifestPin["bytes"] as Number).toLong() && locusSha(manifest) == manifestPin["sha256"])
}
fun locusSha(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { stream ->
        val bytes = ByteArray(1024 * 1024)
        while (true) { val count = stream.read(bytes); if (count < 0) break; digest.update(bytes, 0, count) }
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}
// Schema2 is generated only after the joined JNI and exact stage bridge link/ELF gates.
// The default remains disabled; schema1 CPU-only proof handling is retained below.
fun verifyLocusQnnPackaging(proof: Map<*, *>, directory: File) {
    require(proof["scope"] == "locus-arm64-jni-qnn-packaging" && proof["abi"] == "arm64-v8a" &&
        proof["buildExitCode"] == 0 && proof["ownedProcessesAfter"] == 0 && proof["sourceUnchanged"] == true &&
        proof["elfVerified"] == true && proof["jniExportsVerified"] == true) {
        "Joined JNI/bridge packaging proof incomplete"
    }
    verifyLocusCatalogState(proof)
    verifyLocusDiagnosticSources(proof)
    val production = if (locusDiagnosticCatalog == null && proof["catalogEnabled"] == true) locusProductionQualification() else null
    if (production != null) require(proof["productionQualificationSha256"] == locusSha(file("locus-npu-production-qualification.json")))
    val expected = setOf("libripple_locus_android.so", "libripple_qnn_stage.so")
    val rows = proof["libraries"] as List<*>
    require(rows.size == 2 && rows.map { (it as Map<*, *>)["name"] }.toSet() == expected)
    val root = directory.canonicalFile
    require(root == directory.absoluteFile && !Files.isSymbolicLink(directory.toPath()))
    val files = directory.walkTopDown().onEnter { require(!Files.isSymbolicLink(it.toPath())); true }
        .filter { require(!Files.isSymbolicLink(it.toPath())); it.isFile }
        .map { it.relativeTo(directory).invariantSeparatorsPath }.toSet()
    require(files == expected.map { "arm64-v8a/$it" }.toSet()) { "Exactly two ARM64 LOCUS libraries required" }
    rows.forEach {
        val row = it as Map<*, *>; val name = row["name"] as String
        require(row["file"] == "arm64-v8a/$name")
        val library = root.resolve(row["file"] as String)
        require(library.canonicalFile == library.absoluteFile && library.isFile &&
            library.length() == (row["bytes"] as Number).toLong() && locusSha(library) == row["sha256"])
        val needed = row["needed"] as List<*>
        val allowed = setOf("libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so") +
            if (name == "libripple_locus_android.so") setOf("libripple_qnn_stage.so") else emptySet()
        require(needed.toSet().size == needed.size && needed.all { dep -> dep in allowed })
        if (name == "libripple_locus_android.so") require("libripple_qnn_stage.so" in needed)
    }
    val prepared = proof["sourcePrepared"] as Map<*, *>; val path = File(prepared["path"] as String)
    require(path.isAbsolute && path.isFile && locusSha(path) == prepared["sha256"] &&
        path.length() == (prepared["bytes"] as Number).toLong())
    val sourceRoot = path.canonicalFile.parentFile
    require(sourceRoot.path == File(proof["sourceRoot"] as String).canonicalPath)
    val ready = JsonSlurper().parse(path) as Map<*, *>
    verifyLocusCatalogState(ready)
    require(ready["mainSourceChanged"] == false)
    if (production != null) {
        val native = ready["actualNativePrepared"] as Map<*, *>
        val evidence = production["evidenceDigests"] as Map<*, *>
        require(native["sha256"] == evidence["nativeReady"] && proof["actualNativePreparedSha256"] == evidence["nativeReady"])
        val nativeFile = File(native["path"] as String)
        require(nativeFile.isAbsolute && nativeFile.isFile && !Files.isSymbolicLink(nativeFile.toPath()) &&
            nativeFile.length() == (native["bytes"] as Number).toLong() && locusSha(nativeFile) == native["sha256"])
        val expected = production["libraries"] as List<*>
        require(expected.size == 2 && expected.map { (it as Map<*, *>)["name"] }.toSet() == setOf("libripple_locus_android.so", "libripple_qnn_stage.so"))
        rows.forEach { value ->
            val row = value as Map<*, *>
            val pinned = expected.single { (it as Map<*, *>)["name"] == row["name"] } as Map<*, *>
            require(row["sha256"] == pinned["sha256"] && (row["bytes"] as Number).toLong() == (pinned["bytes"] as Number).toLong())
        }
    }
    (ready["sourceSha256"] as Map<*, *>).forEach { (relative, digest) ->
        val name = relative as String
        require(name.isNotEmpty() && !name.contains('\\') && !name.contains(':') &&
            name.split('/').none { it == "." || it == ".." || it.isEmpty() })
        val file = sourceRoot.resolve(name)
        require(file.canonicalFile == file.absoluteFile && file.isFile && locusSha(file) == digest)
    }
    (ready["externalPins"] as List<*>).forEach {
        val row = it as Map<*, *>; val file = File(row["path"] as String)
        require(file.isAbsolute && file.isFile && !Files.isSymbolicLink(file.toPath()) &&
            file.length() == (row["bytes"] as Number).toLong() && locusSha(file) == row["sha256"])
    }
}
fun verifyLocusNative() {
    if (!rippleLocusNative) return
    require(!coreTestBuild && providers.gradleProperty("ctsEmulatorAbi").orNull != "true") {
        "LOCUS native packaging requires the ordinary ARM64 app"
    }
    val directory = requireNotNull(locusJniRoot) { "Missing rippleLocusJniDir" }
    val proofFile = requireNotNull(locusNativeProof) { "Missing rippleLocusNativeProof" }
    require(locusNativeProofSha?.matches(Regex("[a-f0-9]{64}")) == true && locusSha(proofFile) == locusNativeProofSha) {
        "LOCUS native proof changed"
    }
    val proof = JsonSlurper().parse(proofFile) as Map<*, *>
    if (proof["schema"] == 2) { verifyLocusQnnPackaging(proof, directory); return }
    require(locusDiagnosticCatalog == null) { "Diagnostic catalogs require the joined JNI/bridge proof" }
    require(proof["schema"] == 1 && proof["scope"] == "locus-arm64-jni-packaging" &&
        proof["abi"] == "arm64-v8a" && proof["buildExitCode"] == 0 && proof["ownedProcessesAfter"] == 0 &&
        proof["sourceUnchanged"] == true && proof["elfVerified"] == true && proof["jniExportsVerified"] == true) {
        "LOCUS native compile/static evidence is incomplete"
    }
    val library = directory.resolve("arm64-v8a/libripple_locus_android.so")
    val files = directory.walkTopDown().filter { it.isFile }.map { it.relativeTo(directory).invariantSeparatorsPath }.toSet()
    require(files == setOf("arm64-v8a/libripple_locus_android.so")) { "Unexpected LOCUS native payload" }
    require(proof["librarySha256"] == locusSha(library) && (proof["libraryBytes"] as Number).toLong() == library.length()) {
        "LOCUS native library changed"
    }
    val inputs = proof["sourceFiles"] as Map<*, *>
    require(inputs.keys.containsAll(setOf("rust/ripple-locus-android/Cargo.toml", "rust/ripple-locus-android/Cargo.lock",
        "rust/ripple-locus-android/src/lib.rs", "rust/ripple-locus-runtime/src/lib.rs"))) { "LOCUS source identity is incomplete" }
    val sourceRoot = rootProject.projectDir.canonicalFile
    inputs.forEach { (relative, expected) ->
        val name = relative as String
        require(name.startsWith("rust/") && !name.contains("..") && !name.contains('\\')) { "Invalid LOCUS source path" }
        val input = sourceRoot.resolve(name).canonicalFile
        require(input.toPath().startsWith(sourceRoot.toPath()) && locusSha(input) == expected) { "LOCUS native source changed: $name" }
    }
}
verifyLocusNative()

android {
    namespace = "com.plasticbuild.ripple"
    compileSdk = 37
    compileSdkMinor = 1
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "com.plasticbuild.ripple.app"
        manifestPlaceholders["directHexagonEnabled"] = rippleDirectHexagon.toString()
        minSdk = 29
        targetSdk = 36
        versionCode = 227
        versionName = "Build 85"
        buildConfigField("boolean", "CORE_TEST_BUILD", coreTestBuild.toString())
        buildConfigField("boolean", "LOCUS_NATIVE_ENABLED", rippleLocusNative.toString())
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
            if (locusDiagnosticCatalog != null) applicationIdSuffix = ".locus193diag"
            buildConfigField("boolean", "BUILD62_QA_ENABLED", rippleBuild62Qa.toString())
            if (rippleBuild62Qa) applicationIdSuffix = ".build62qa"
            buildConfigField("boolean", "PERFORMANCE_QA_ENABLED", ripplePerformanceQa.toString())
            if (ripplePerformanceQa) applicationIdSuffix = ".intent151qa"
            // Opt-in QA exercises full R8 on the supplied debug-source-set x86 runtime.
            // AGP disables optimization and obfuscation for debuggable builds.
            // Ordinary debug retains diagnostics for the activation release gate.
            val optimizedDebug = providers.gradleProperty("rippleMinifyDebug").orNull == "true"
            buildConfigField("boolean", "GENIEX_ENABLED", rippleGenieX.toString())
            buildConfigField("boolean", "DIRECT_HEXAGON_ENABLED", rippleDirectHexagon.toString())
            buildConfigField("boolean", "DIRECT_HEXAGON_RELEASE_QUALIFIED", "false")
            buildConfigField("boolean", "DIRECT_HEXAGON_SINGLE_IMAGE_BUDGET_QUALIFIED", "false")
            if (rippleDirectHexagon) applicationIdSuffix = ".direct161qa"
            buildConfigField("boolean", "NPU_QA_ENABLED", rippleNpuQa.toString())
            if (rippleNpuQa) applicationIdSuffix = ".npu63qa"
            isDebuggable = !optimizedDebug
            isMinifyEnabled = optimizedDebug
            isShrinkResources = optimizedDebug
            if (optimizedDebug) {
                proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro", "geniex-keep.pro", "litertlm-keep.pro", "optimized-test-target-proguard-rules.pro")
                testProguardFiles("test-proguard-rules.pro")
            }
            if (rippleCoexistQa != null) applicationIdSuffix = ".$rippleCoexistQa"
            if (rippleBuild62Qa || ripplePerformanceQa) signingConfig = signingConfigs.getByName("debug")
            else if (providers.environmentVariable("CIRCLE_KEYSTORE_FILE").isPresent) signingConfig = signingConfigs.getByName("custom")
        }
        release {
            buildConfigField("boolean", "BUILD62_QA_ENABLED", "false")
            buildConfigField("boolean", "PERFORMANCE_QA_ENABLED", "false")
            buildConfigField("boolean", "GENIEX_ENABLED", "false")
            buildConfigField("boolean", "DIRECT_HEXAGON_ENABLED", directReleaseQualified.toString())
            buildConfigField("boolean", "DIRECT_HEXAGON_RELEASE_QUALIFIED", directReleaseQualified.toString())
            buildConfigField("boolean", "DIRECT_HEXAGON_SINGLE_IMAGE_BUDGET_QUALIFIED", directSingleImageBudgetQualified.toString())
            manifestPlaceholders["directHexagonEnabled"] = directReleaseQualified.toString()
            buildConfigField("boolean", "NPU_QA_ENABLED", "false")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro", "geniex-keep.pro", "litertlm-keep.pro")
            if (providers.environmentVariable("CIRCLE_KEYSTORE_FILE").isPresent) signingConfig = signingConfigs.getByName("custom")
        }
    }
    // Root-staged pinned LiteRT-LM NPU runtime (minimal QNN set) and its unaltered notices.
    // arm64-v8a only; abiFilters drop it from emulator builds. verifyLiteRtNpuRuntime checks the exact files.
    if (rippleDirectHexagon) {
        require(!rippleBuild62Qa && !rippleNpuQa && !ripplePerformanceQa) { "Choose one isolated diagnostic app." }
        sourceSets.getByName("debug").jniLibs.srcDir("src/directHexagon/jniLibs")
        sourceSets.getByName("debug").assets.srcDir("src/directHexagon/assets")
        // Keep QA shortcuts inside the isolated package; production keeps its own package resource.
        sourceSets.getByName("debug").res.srcDir("src/directHexagon/res")
    }
    if (directReleaseQualified) {
        sourceSets.getByName("release").jniLibs.srcDir("src/directHexagon/jniLibs")
        sourceSets.getByName("release").assets.srcDir("src/directHexagon/assets")
    }
    if (rippleDirectHexagon || directReleaseQualified) {
        packaging.jniLibs.keepDebugSymbols += listOf("libggml-base.so", "libggml-cpu.so", "libggml-hexagon.so",
            "libggml-opencl.so", "libggml-rpc.so", "libggml.so", "libllama-common.so", "libllama.so", "libmtmd.so",
            "libripple_direct_hexagon.so", "libripple_gguf_expand.so").map { "**/$it" }
    }
    if (locusDiagnosticCatalog != null) {
        sourceSets.getByName("main").java.setSrcDirs(listOf(requireNotNull(locusDiagnosticSources)))
        sourceSets.getByName("debug").manifest.srcFile(requireNotNull(locusDiagnosticManifest))
    }
    sourceSets.getByName("main").jniLibs.srcDir("src/litertNpu/jniLibs")
    if (rippleLocusNative) {
        sourceSets.getByName("main").jniLibs.srcDir(requireNotNull(locusJniRoot))
        packaging.jniLibs.keepDebugSymbols += listOf("**/libripple_locus_android.so", "**/libripple_qnn_stage.so")
    } else {
        packaging.jniLibs.excludes += listOf("**/libripple_locus_android.so", "**/libripple_qnn_stage.so")
    }
    sourceSets.getByName("main").assets.srcDir("src/litertNpu/assets")
    // Build 71: the verified Document tool pack ZIP staged by prepareBundledDocumentPack
    // (empty when -PrippleDocumentToolsPack is not set).
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/bundledDocumentPackAssets").get().asFile)
    if (rippleBuild62Qa) {
        sourceSets.getByName("debug").res.srcDir("src/build62Qa/res")
        sourceSets.getByName("debug").manifest.srcFile("src/build62Qa/AndroidManifest.xml")
    }
    if (rippleNpuQa) {
        sourceSets.getByName("debug").res.srcDir("src/npuQa/res")
        sourceSets.getByName("debug").manifest.srcFile("src/npuQa/AndroidManifest.xml")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    testOptions { unitTests.isIncludeAndroidResources = true }
    packaging {
        jniLibs.useLegacyPackaging = true
        // Preserve the exact independently checked optional formula runtime bytes.
        jniLibs.keepDebugSymbols += listOf("**/libonnxruntime.so", "**/libonnxruntime4j_jni.so")
        // Build 57 runs local text/vision in Rust. Retain the old control binary
        // in source/evidence, but never put its C++ inference engine in the APK.
        jniLibs.excludes += "**/libripple_vision.so"
        // Pinned Qualcomm runtime bytes are packaged exactly; the worker verifies their SHA-256 before use.
        jniLibs.keepDebugSymbols += listOf("**/libQnn*.so", "**/libLiteRtDispatch_Qualcomm.so")
        // The NPU provider never runs on the x86_64 emulator; omit the SDK's 26 MB x86_64 JNI there.
        if (providers.gradleProperty("ctsEmulatorAbi").orNull == "true") jniLibs.excludes += "**/liblitertlm_jni.so"
    }
    androidResources {
        // The bundled Document tool pack is already compressed; re-deflating it only slows packaging.
        noCompress += listOf("tflite", "tflite.jpg", "binarypb", "bin", "zip")
        // Scoped dependency notice directories begin with '_'. Retain those assets
        // while preserving Android's other default VCS/hidden/backup exclusions.
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~" +
            if (coreTestBuild) ":!offline-pdf:!document-gate:document-tools-pack.json:!document-tools-pack.zip" else ""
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

androidComponents.beforeVariants { variant ->
    if (locusDiagnosticCatalog != null && variant.buildType != "debug") variant.enable = false
    if (variant.buildType == "release" && !directReleaseQualified) variant.enable = false
    if (rippleDirectHexagon && variant.buildType != "debug") variant.enable = false
    if (rippleBuild62Qa && variant.buildType != "debug") variant.enable = false
    if (ripplePerformanceQa && variant.buildType != "debug") variant.enable = false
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

// Build 71 bundles the optional Document tool pack into the APK when
// rippleDocumentToolsPack=<path to the verified ZIP> is set via -P or the uncommitted
// root local.properties (the 211 MB ZIP itself is never committed). The bytes are
// checked against the pinned spec before packaging, so a wrong or stale pack fails
// the build. See BUILD71-BUNDLED-DOCPACK.md.
val localBuildProperties = Properties().apply {
    val local = rootProject.file("local.properties")
    if (local.isFile) local.inputStream().use { load(it) }
}
val rippleDocumentToolsPack = providers.gradleProperty("rippleDocumentToolsPack").orNull
    ?: localBuildProperties.getProperty("rippleDocumentToolsPack")?.takeIf { it.isNotBlank() }
val prepareBundledDocumentPack = tasks.register("prepareBundledDocumentPack") {
    val specFile = file("src/main/assets/document-tools-pack.json")
    val target = layout.buildDirectory.file("generated/bundledDocumentPackAssets/document-tools-pack.zip")
    inputs.file(specFile)
    inputs.property("rippleDocumentToolsPack", rippleDocumentToolsPack ?: "")
    outputs.file(target)
    doLast {
        val out = target.get().asFile
        val source = rippleDocumentToolsPack?.let { File(it) }
        if (source == null) {
            out.delete()
            return@doLast
        }
        require(source.isFile) { "Missing Document tool pack ZIP: ${source.path} (see BUILD71-BUNDLED-DOCPACK.md)" }
        val spec = JsonSlurper().parse(specFile) as Map<*, *>
        val expectedBytes = (spec["zipBytes"] as Number).toLong()
        val expectedSha = spec["zipSha256"] as String
        require(source.length() == expectedBytes) {
            "Document tool pack size mismatch: ${source.length()} != $expectedBytes — choose the matching ZIP" }
        val digest = MessageDigest.getInstance("SHA-256")
        source.inputStream().use { stream ->
            val buffer = ByteArray(1024 * 1024)
            while (true) { val n = stream.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        require(actual == expectedSha) { "Document tool pack SHA-256 mismatch: $actual != $expectedSha — choose the matching ZIP" }
        out.parentFile.mkdirs()
        Files.copy(source.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING)
        logger.lifecycle("Bundled Document tool pack: ${source.path} (${source.length()} bytes, sha256 verified)")
    }
}
tasks.named("preBuild").configure { dependsOn(prepareBundledDocumentPack) }
tasks.configureEach {
    if (name == "mergeReleaseNativeLibs" || name == "packageRelease") dependsOn("verifyBuild57RustRelease")
}

// Optional Qualcomm SDK uses a separate Rust bridge and independent artifact proof.
fun verifyGenieXProof(release: Boolean) {
    if (providers.gradleProperty("ctsEmulatorAbi").orNull == "true") return
    val externalProof = providers.gradleProperty("rippleGenieXProof").orNull
    check(externalProof == null || (rippleNpuQa && !release)) { "External proof is isolated-QA only" }
    val proofFile = externalProof?.let { file(it).canonicalFile }
        ?: rootProject.file("build/geniex-verification-arm64-v8a.json")
    if (externalProof != null) {
        check(!proofFile.toPath().startsWith(rootProject.projectDir.canonicalFile.toPath())) {
            "Keep the Build 63 QA static proof outside source"
        }
    }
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
    // Official MIT Android runtime, vendored for reproducible offline builds. No startup provider.
    implementation(files("libs/onnxruntime-android-1.23.2.aar"))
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

tasks.register("verifyFormulaRuntime") {
    val runtime = file("libs/onnxruntime-android-1.23.2.aar")
    inputs.file(runtime)
    doLast {
        check(runtime.length() == 30241654L) { "Formula runtime size differs from the reviewed artifact" }
        val digest = MessageDigest.getInstance("SHA-256")
        runtime.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        check(digest.digest().joinToString("") { "%02x".format(it) } ==
            "82048d1f462218adae4ba76477089ab0ba76093d84f733540066db1a8ba6b827") {
            "Formula runtime hash differs from the reviewed artifact"
        }
    }
}
tasks.named("preBuild").configure { dependsOn("verifyFormulaRuntime") }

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
        // PUBLIC SOURCE EXPORT: only excluded private document-pack input validation is replaced.
        // The frozen normal catalogs, native/application code and coreTestBuild=false remain unchanged.
        val expected = mapOf(
            "document-tools-pack.json" to "1a54fc2125e57fbe9e7a6324d4fb1ab4f66da489fa923c43691c29284685095c",
            "offline-pdf/assistant-pdf-tools.json" to "881334a63b2544b6c411f8c9a303770b53d0b7299d47b785223f8dd801f855dd",
            "offline-pdf/conversion/catalog.json" to "f40b0f49fd5a48a2ba8adb5541ecb0578576ff5f605e03f24c1a56a1a0630c06",
            "offline-pdf/ripple-shared-assets.json" to "89eb4135d99991f375f7fdc343449162684ac65be5868e83259cc069d48110da",
        )
        expected.forEach { (name, checksum) ->
            val asset = root.resolve(name)
            check(asset.isFile) { "Missing frozen public document catalog: $name" }
            val digest = MessageDigest.getInstance("SHA-256")
            asset.inputStream().use { stream ->
                val buffer = ByteArray(65536)
                while (true) { val count = stream.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
            }
            check(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == checksum) { "Frozen public document catalog changed: $name" }
        }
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
            path
        }
        check(packPaths == packPaths.sorted() && packPaths.toSet().size == packPaths.size)
        check(packRows.sumOf { (it["bytes"] as Number).toLong() } <= 512L * 1024 * 1024)
        val exclusions = omitted.map { "offline-pdf/$it" } + packPaths
        val actualPdfPaths = root.resolve("offline-pdf").walkTopDown().filter { it.isFile }
            .map { it.relativeTo(root).invariantSeparatorsPath }.toSet()
        check(actualPdfPaths == thin) { "Regenerate the document pack before packaging changed PDF assets" }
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

// Aggregate tasks must also stay inside the isolated debug variant when QA is selected.
androidComponents.beforeVariants { variant ->
    if (rippleNpuQa && variant.buildType != "debug") variant.enable = false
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
                    if (rippleNpuQa && variant.buildType == "debug") {
                        val bridge = zip.getEntry("lib/arm64-v8a/libripple_geniex.so")
                        check(bridge != null) { "Build 63 NPU QA is missing its ARM64 GenieX bridge" }
                        val receipt = groovy.json.JsonSlurper().parse(rootProject.file("rust/geniex-build/arm64-v8a.json")) as Map<*, *>
                        val digest = MessageDigest.getInstance("SHA-256")
                        zip.getInputStream(bridge).use { stream ->
                            val buffer = ByteArray(65536)
                            while (true) { val count = stream.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
                        }
                        check(bridge.size == (receipt["installedBytes"] as Number).toLong() &&
                            digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == receipt["installedSha256"]) {
                            "Build 63 NPU QA bridge differs from its compiled-source receipt"
                        }
                    }
                }
            }
        }
    }
    tasks.matching { it.name == "package$taskSuffix" }.configureEach { finalizedBy(verify) }
}

// Independent direct runtime verification. This cannot satisfy or replace the Rust ABI gate.
tasks.register("verifyDirectHexagonRuntime") {
    onlyIf { rippleDirectHexagon || directReleaseQualified }
    doLast {
        fun sha(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { stream -> val buffer=ByteArray(65536)
                while(true) { val n=stream.read(buffer); if(n<0) break; digest.update(buffer,0,n) } }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        val manifest=file("src/directHexagon/assets/direct-hexagon/runtime.json")
        check(sha(manifest)=="482b5c6e37b74686d488a091a44fe617073f69c8841b3edd2fb9209100e3f75d")
        val spec=groovy.json.JsonSlurper().parse(manifest) as Map<*, *>
        check(spec["schema"]==1 && spec["upstreamCommit"]=="7d7f0287530bc8981690f361d8c1627dbae1c99a" && spec["hardwareQualified"]==false &&
            spec["wrapperRevision"]=="r10" && spec["visionBackend"]=="per-profile" && spec["resultContract"]=="r8-template-vision-thinking-scheduled")
        // Original compiler/phone records stay unchanged. This separate, pinned
        // transformation removes debug sections only; it is not a new device proof.
        val post=spec["postProcessing"] as Map<*, *>
        check(post["recipe"]=="native/debug-symbols/POSTPROCESS-PINS-b12211.json" &&
            post["originalRuntimeManifestSha256"]=="181354dbcc14030df8442778d78e3ff149450fc11ef480b58b6097c64e20b7c7")
        val directPostFile=rootProject.file(post["recipe"].toString())
        check(directPostFile.isFile && directPostFile.canonicalFile==directPostFile.absoluteFile && directPostFile.length()==5041L &&
            sha(directPostFile)=="1d7f9f504f569f52e1362a777c5134c75d7a7e37d3ffbf125050082e554b85fe" &&
            post["bytes"]==directPostFile.length().toInt() && post["sha256"]==sha(directPostFile))
        val directTransform=JsonSlurper().parse(directPostFile) as Map<*, *>
        check(directTransform["schema"]==1 && directTransform["scope"]=="direct-runtime-strip-debug-only" &&
            directTransform["physicalSmokeStatus"]=="pending")
        val originalQualification = if (directReleaseQualified) {
            val promotionFile=rootProject.file("native/direct-hexagon/RELEASE-PROMOTION.json")
            check(promotionFile.isFile && promotionFile.canonicalFile==promotionFile.absoluteFile)
            val promotion=JsonSlurper().parse(promotionFile) as Map<*, *>
            check(promotion["schema"]==1 && promotion["scope"]=="direct-runtime-release-promotion" &&
                promotion["runtimeManifestSha256"]=="482b5c6e37b74686d488a091a44fe617073f69c8841b3edd2fb9209100e3f75d" &&
                promotion["nativeSha256"]=="67ac2f5addebb2065319b1f738cdcec538388280092138952abc33b4eb6d3f92")
            val promotedPin=promotion["promotedReleaseQualification"] as Map<*, *>
            check(promotedPin["path"]=="app/direct-hexagon-release-qualification.json")
            val promotedFile=rootProject.file(promotedPin["path"].toString())
            check(promotedFile.isFile && promotedFile.canonicalFile==promotedFile.absoluteFile &&
                promotedFile.length()==(promotedPin["bytes"] as Number).toLong() && sha(promotedFile)==promotedPin["sha256"])
            val runtimePin=promotion["runtimeManifest"] as Map<*, *>
            check(runtimePin["path"]=="app/src/directHexagon/assets/direct-hexagon/runtime.json" &&
                (runtimePin["bytes"] as Number).toLong()==manifest.length() && runtimePin["sha256"]==sha(manifest))
            listOf("testedQaSourceTreeSha256", "testedQaApkSha256").forEach { key ->
                check(promotion[key]==directQualification[key]) { "Direct promotion QA binding changed: $key" }
            }
            val evidence=promotion["evidence"] as Map<*, *>
            listOf("all28AppAcceptanceSha256", "orcaPreparationAcceptanceSha256",
                "automaticBenchmarkAcceptanceSha256", "singleCpuImageAcceptanceSha256").forEach { key ->
                check(evidence[key]==directQualification[key]) { "Direct promotion evidence binding changed: $key" }
            }
            promotion["originalReleaseQualification"] as Map<*, *>
        } else directTransform["originalReleaseQualification"] as Map<*, *>
        val bindings=mutableListOf(directTransform["recipe"] as Map<*, *>, directTransform["proof"] as Map<*, *>, originalQualification)
        bindings.forEach { binding ->
            val input=rootProject.file(binding["path"].toString())
            check(input.isFile && input.canonicalFile==input.absoluteFile &&
                input.length()==(binding["bytes"] as Number).toLong() && sha(input)==binding["sha256"])
        }
        val originalRecipes=directTransform["originalRecipes"] as Map<*, *>
        check(originalRecipes.keys==setOf("native/direct-hexagon/BUILD-PINS.json"))
        originalRecipes.forEach { (path, hash) -> check(sha(rootProject.file(path.toString()))==hash) }
        val directTransformedRows=(directTransform["files"] as List<*>).map { it as Map<*, *> }
        val directTransformed=directTransformedRows.associateBy { it["path"].toString().substringAfterLast('/') }
        check(directTransformedRows.size==10 && directTransformed.size==10 && directTransformedRows.all {
            it["path"]=="app/src/directHexagon/jniLibs/arm64-v8a/"+it["path"].toString().substringAfterLast('/') })
        fun directOutput(name: String, original: Map<*, *>): Map<*, *> {
            val pair=checkNotNull(directTransformed[name])
            val input=pair["original"] as Map<*, *>
            check(input["bytes"]==original["bytes"] && input["sha256"]==original["sha256"])
            return pair["transformed"] as Map<*, *>
        }
        val sourceRows=(spec["wrapperSources"] as List<*>).map { it as Map<*, *> }
        val sourcePaths=setOf("native/direct-hexagon/ripple_direct_jni.cpp", "native/direct-hexagon/stream_stop.h",
            "native/direct-hexagon/fallback_templates.h", "native/direct-hexagon/thinking_prefill.h", "native/direct-hexagon/context_budget.h")
        check(sourceRows.size==5 && sourceRows.map { it["path"].toString() }.toSet()==sourcePaths)
        sourceRows.forEach { row ->
            val input=rootProject.file(row["path"].toString())
            check(input.isFile && input.canonicalFile==input.absoluteFile &&
                input.length()==(row["bytes"] as Number).toLong() && sha(input)==row["sha256"]) { "Direct Hexagon wrapper source changed; rebuild and review its binary binding." }
        }
        val sourceBuild=spec["sourceBuild"] as Map<*, *>
        check(sourceBuild["recipe"]=="native/direct-hexagon/BUILD-PINS.json")
        val recipeFile=rootProject.file(sourceBuild["recipe"].toString())
        check(recipeFile.isFile && recipeFile.canonicalFile==recipeFile.absoluteFile &&
            recipeFile.length()==(sourceBuild["bytes"] as Number).toLong() && sha(recipeFile)==sourceBuild["sha256"])
        val recipe=groovy.json.JsonSlurper().parse(recipeFile) as Map<*, *>
        val recipeBinary=recipe["expectedBinary"] as Map<*, *>
        check(recipe["schema"]==1 && recipe["wrapperRevision"]=="r10" &&
            recipeBinary["sha256"]==sourceBuild["binarySha256"])
        val recipeSources=(recipe["sources"] as List<*>).map { it as Map<*, *> }
        check(recipeSources.size==5 && recipeSources.all { row -> sourceRows.any {
            it["path"]=="native/direct-hexagon/"+row["path"] && it["bytes"]==row["bytes"] && it["sha256"]==row["sha256"] } })
        val rows=(spec["files"] as List<*>).map { it as Map<*, *> }; check(rows.size==11)
        val expected=rows.map { it["name"].toString() }.toSet(); check(expected.size==11)
        val wrapperRow=rows.single { it["name"]=="libripple_direct_hexagon.so" }
        val wrapperOutput=directOutput("libripple_direct_hexagon.so", recipeBinary)
        check(wrapperRow["sha256"]==wrapperOutput["sha256"] && wrapperRow["bytes"]==wrapperOutput["bytes"])
        val originalHosts=(recipe["hostLibraries"] as List<*>).map { it as Map<*, *> }
        check(originalHosts.size==9 && originalHosts.map { it["name"] }.toSet().size==9)
        originalHosts.forEach { input ->
            val output=directOutput(input["name"].toString(), input)
            val actual=rows.single { it["name"]==input["name"] && it["kind"]=="host" }
            check(actual["bytes"]==output["bytes"] && actual["sha256"]==output["sha256"])
        }
        val libDir=file("src/directHexagon/jniLibs/arm64-v8a")
        check(libDir.listFiles()!!.map { it.name }.toSet()==(expected-"libggml-htp-v79.so")+"libripple_gguf_expand.so")
        rows.forEach { row ->
            val name=row["name"].toString()
            val input=if(row["kind"]=="dsp") file("src/directHexagon/assets/direct-hexagon/$name") else File(libDir,name)
            check(input.isFile && input.canonicalFile==input.absoluteFile && input.length()==(row["bytes"] as Number).toLong() && sha(input)==row["sha256"])
        }
        // Separate FD-only preparation library. It never satisfies inference/DSP proof. Its
        // on-disk bytes remain the r9 transform's debug-sections-only output, pinned here.
        val converterRecipeFile=rootProject.file("native/direct-orca/BUILD-PINS.json")
        check(converterRecipeFile.isFile && sha(converterRecipeFile)=="960d8f8329d7b6a78e4d068069c20a2efe6a42cb28f05aa023fc6895572f91bd")
        val converter=groovy.json.JsonSlurper().parse(converterRecipeFile) as Map<*, *>
        check(converter["schema"]==1 && converter["scope"]=="separate-fd-Orca-converter-rebuild")
        val converterSources=(converter["sources"] as List<*>).map { it as Map<*, *> }
        check(converterSources.map { it["path"] }.toSet()==setOf("q5_to_q8.h","q5_to_q8.cpp","q5_to_q8_jni.cpp","q5_to_q8_test.cpp") && converterSources.size==4)
        (converterSources+listOf((converter["recipe"] as Map<*, *>),(converter["runner"] as Map<*, *>))).forEach { row ->
            val input=rootProject.file("native/direct-orca/"+row["path"])
            check(input.isFile && input.canonicalFile==input.absoluteFile && input.length()==(row["bytes"] as Number).toLong() && sha(input)==row["sha256"])
        }
        val converterBinary=converter["expectedLibrary"] as Map<*, *>
        check(converterBinary["path"]=="libripple_gguf_expand.so" && converterBinary["bytes"]==6224024 &&
            converterBinary["sha256"]=="d45c65872417eab687a55fccafd51934e4c57a6dd3e8c6c60f2091eb1d631cfe")
        val postFile=rootProject.file("native/debug-symbols/POSTPROCESS-PINS.json")
        check(postFile.isFile && postFile.canonicalFile==postFile.absoluteFile && postFile.length()==5526L &&
            sha(postFile)=="3a8060613f9fc2f9229369cae855ae2db20cece4557c3550603fdb4dffb73e1a")
        val transform=JsonSlurper().parse(postFile) as Map<*, *>
        check(transform["schema"]==1 && transform["scope"]=="direct-runtime-strip-debug-only" &&
            transform["physicalSmokeStatus"]=="pending") // Immutable static evidence; later phone proof is separate.
        val transformedRows=(transform["files"] as List<*>).map { it as Map<*, *> }
        val transformed=transformedRows.associateBy { it["path"].toString().substringAfterLast('/') }
        val converterPair=checkNotNull(transformed["libripple_gguf_expand.so"])
        val converterOriginal=converterPair["original"] as Map<*, *>
        check(converterOriginal["bytes"]==converterBinary["bytes"] && converterOriginal["sha256"]==converterBinary["sha256"])
        val converterOutput=converterPair["transformed"] as Map<*, *>
        val converterFile=File(libDir,"libripple_gguf_expand.so")
        check(converterFile.isFile && converterFile.canonicalFile==converterFile.absoluteFile &&
            converterFile.length()==(converterOutput["bytes"] as Number).toLong() && sha(converterFile)==converterOutput["sha256"])
    }
}
tasks.named("preBuild").configure { dependsOn("verifyDirectHexagonRuntime") }

val verifyLocusNativePackaging = tasks.register("verifyLocusNativePackaging") { doLast { verifyLocusNative() } }
tasks.named("preBuild").configure { dependsOn(verifyLocusNativePackaging) }
tasks.configureEach { if (name.startsWith("merge") && name.endsWith("NativeLibs")) dependsOn(verifyLocusNativePackaging) }
