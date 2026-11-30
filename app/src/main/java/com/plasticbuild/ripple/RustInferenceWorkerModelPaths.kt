package com.plasticbuild.ripple

import java.io.File

/** Worker admission only: all real inputs remain inside this application's roots. */
internal object RustInferenceWorkerModelPaths {
    fun validate(request: RustInferenceWorkerRequest, applicationRoots: List<File>) =
        validate(RustInferenceWorkerModel.from(request), applicationRoots)

    fun validate(request: RustInferenceWorkerModel, applicationRoots: List<File>) {
        val roots = applicationRoots.map { it.canonicalFile }
        fun local(path: String, directory: Boolean) {
            val file = File(path)
            require(file.isAbsolute)
            val canonical = file.canonicalFile
            require(roots.any { canonical.path.startsWith(it.path + File.separator) })
            require(if (directory) canonical.isDirectory else canonical.isFile)
        }
        local(request.model, directory = false)
        if (request.profile.supportsImages) local(request.projector, directory = false)
        else require(request.projector.isEmpty())
        local(request.originalAssets, directory = true)
    }
}
