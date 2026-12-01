package com.plasticbuild.ripple

import org.json.JSONObject

/** Trusted catalog expectation, retained independently by parent and worker. Never inferred from JSON. */
internal class LocusPreparationExpectation(private val plan:LocusPreparationPlan) {
    fun validate(result:JSONObject) {
        val p=result.getJSONObject("preparationInstallation")
        require(p.keys().asSequence().toSet()==setOf("kind","installedManifestSha256","learnedFileSha256",
            "fullOriginalFilesVerifiedOnThisOpen","originalModel"))
        require(p.getString("kind")=="exact_bundle" && p.getString("installedManifestSha256")==plan.bundleManifestSha256 &&
            p.getString("learnedFileSha256")==plan.learnedFileSha256)
        val originalVerified=p.get("fullOriginalFilesVerifiedOnThisOpen")
        require(originalVerified is Boolean && !originalVerified) {"Derived bundle cannot claim full original-file verification"}
        val m=p.getJSONObject("originalModel");val expected=mapOf("manifest" to plan.originalModel.manifest,
            "base" to plan.originalModel.base,"locus" to plan.originalModel.locus,"selection" to plan.originalModel.selection,
            "tokenizer" to plan.originalModel.tokenizer,"processor" to plan.originalModel.processor)
        require(m.keys().asSequence().toSet()==expected.keys)
        expected.forEach { (key,value)->require(m.getString(key)==value) }
        require(result.getString("manifestSha256")==plan.originalModel.manifest)
    }
}
