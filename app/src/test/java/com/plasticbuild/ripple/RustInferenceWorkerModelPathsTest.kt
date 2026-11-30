package com.plasticbuild.ripple

import java.io.File
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RustInferenceWorkerModelPathsTest {
    @get:Rule val temporary = TemporaryFolder()
    private data class Fixture(val root: File, val model: File, val projector: File, val metadata: File) {
        fun request(profile: RustInferenceWorkerProfile = RustInferenceWorkerProfile.QWEN35_TEXT) =
            RustInferenceWorkerRequest(profile, model.path, if (profile.supportsImages) projector.path else "",
                metadata.path, "public system", listOf(RustInferenceWorkerMessage(RustInferenceWorkerRole.USER, "public question")))
    }
    private fun fixture(): Fixture {
        val root = temporary.newFolder().canonicalFile
        val modelDirectory = File(root, "models").apply { mkdir() }
        return Fixture(root, File(modelDirectory, "model.gguf").apply { writeBytes(byteArrayOf(1)) },
            File(modelDirectory, "projector.gguf").apply { writeBytes(byteArrayOf(2)) },
            File(root, "metadata").apply { mkdir() })
    }
    private fun refuses(request: RustInferenceWorkerRequest, root: File) {
        assertThrows(IllegalArgumentException::class.java) { RustInferenceWorkerModelPaths.validate(request, listOf(root)) }
    }

    @Test fun everyTextProfileAdmitsExistingPrivateModelAndMetadataWithoutAProjector() {
        val f = fixture()
        for (profile in RustInferenceWorkerProfile.entries.filterNot { it.supportsImages })
            RustInferenceWorkerModelPaths.validate(f.request(profile), listOf(f.root))
    }
    @Test fun originalVisionProfilesStillRequireAnExistingPrivateProjector() {
        val f = fixture()
        for (profile in RustInferenceWorkerProfile.entries.filter { it.supportsImages }) {
            val request = f.request(profile)
            RustInferenceWorkerModelPaths.validate(request, listOf(f.root))
            refuses(request.copy(projector = ""), f.root)
            refuses(request.copy(projector = File(f.root, "missing.gguf").path), f.root)
        }
    }
    @Test fun aTextProfileCannotSmuggleAnUnusedProjectorPath() {
        val f = fixture()
        refuses(f.request().copy(projector = f.projector.path), f.root)
        refuses(f.request().copy(projector = "relative.gguf"), f.root)
    }
    @Test fun existingInputsOutsideTheApplicationRootAreRefused() {
        val f = fixture()
        val outside = temporary.newFolder().canonicalFile
        val file = File(outside, "outside.gguf").apply { writeBytes(byteArrayOf(3)) }
        refuses(f.request().copy(model = file.path), f.root)
        refuses(f.request().copy(originalAssets = outside.path), f.root)
        refuses(f.request(RustInferenceWorkerProfile.FAST).copy(projector = file.path), f.root)
    }
    @Test fun canonicalTraversalAndSiblingPrefixDoNotEscapeTheOwnedRoot() {
        val f = fixture()
        val outside = File(f.root.parentFile, f.root.name + "-sibling").apply { mkdir() }
        try {
            val file = File(outside, "outside.gguf").apply { writeBytes(byteArrayOf(3)) }
            refuses(f.request().copy(model = file.path), f.root)
            refuses(f.request().copy(model = File(f.root, "../${outside.name}/outside.gguf").path), f.root)
        } finally { File(outside, "outside.gguf").delete(); outside.delete() }
    }
    @Test fun wrongFileTypesAndMissingInputsAreRefused() {
        val f = fixture()
        refuses(f.request().copy(model = f.metadata.path), f.root)
        refuses(f.request().copy(originalAssets = f.model.path), f.root)
        refuses(f.request().copy(model = File(f.root, "missing.gguf").path), f.root)
        refuses(f.request(RustInferenceWorkerProfile.FAST).copy(projector = f.metadata.path), f.root)
    }
    @Test fun everySuppliedPathMustBeAbsoluteAndRootsAreNotInputDirectories() {
        val f = fixture()
        refuses(f.request().copy(model = "model.gguf"), f.root)
        refuses(f.request().copy(originalAssets = "metadata"), f.root)
        refuses(f.request(RustInferenceWorkerProfile.FAST).copy(projector = "projector.gguf"), f.root)
        refuses(f.request().copy(originalAssets = f.root.path), f.root)
    }
    @Test fun legitimateCanonicalAliasesInsideTheApplicationRemainAccepted() {
        val f = fixture()
        val request = f.request().copy(model = File(f.model.parentFile, "./model.gguf").path,
            originalAssets = File(f.root, "./metadata").path)
        RustInferenceWorkerModelPaths.validate(request, listOf(File(f.root, ".")))
    }

    @Test fun loadOnlyPathsUseTheSameCanonicalRootAndProjectorRules() {
        val f = fixture()
        for (profile in listOf(RustInferenceWorkerProfile.FAST, RustInferenceWorkerProfile.QWEN35_TEXT)) {
            val model = RustInferenceWorkerModel.from(f.request(profile))
            RustInferenceWorkerModelPaths.validate(model, listOf(f.root))
            assertThrows(IllegalArgumentException::class.java) {
                RustInferenceWorkerModelPaths.validate(model.copy(model = f.metadata.path), listOf(f.root))
            }
            assertThrows(IllegalArgumentException::class.java) {
                RustInferenceWorkerModelPaths.validate(model.copy(originalAssets = f.root.path), listOf(f.root))
            }
            assertThrows(IllegalArgumentException::class.java) {
                RustInferenceWorkerModelPaths.validate(model.copy(projector = if (profile.supportsImages) "" else f.projector.path), listOf(f.root))
            }
        }
    }

}
