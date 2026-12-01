package com.plasticbuild.ripple

import java.security.MessageDigest

/** Original upstream files, never a merged safetensors identity. No caller-controlled URLs. */
internal class LocusOriginalModelPlan private constructor(
    val entries: List<Entry>, val manifest: String, val production: Boolean,
) {
    data class Entry(val group: String, val name: String, val repository: String,
        val revision: String, val bytes: Long, val sha256: String) {
        val url: String get() = "https://huggingface.co/$repository/resolve/$revision/$name"
        fun storageFile() = LocalModelFile(name, bytes, sha256, url)
    }
    val identity: String = sha256(manifest.toByteArray(Charsets.UTF_8))
    val totalBytes: Long = entries.sumOf { it.bytes }
    val groups: List<String> = listOf("base", "locus")

    init {
        require(entries.size == 11 && entries.map { it.group + "/" + it.name }.distinct().size == 11)
        require(entries.all { it.group in groups && it.name.matches(Regex("[A-Za-z0-9_.-]+")) &&
            it.name != "." && it.name != ".." && it.bytes > 0L &&
            it.sha256.matches(Regex("[a-f0-9]{64}")) && it.revision.matches(Regex("[a-f0-9]{40}")) })
        require(manifest.toByteArray(Charsets.UTF_8).size < 16384)
    }

    companion object {
        val LOCUS_2B: LocusOriginalModelPlan = LocusOriginalModelPlan(listOf(
            Entry("base", "chat_template.json", "Qwen/Qwen3-VL-2B-Instruct", "89644892e4d85e24eaac8bacfd4f463576704203", 5502L, "6f8a6a55027e3da5160105556cda5dd69f6423f1c32645f6730d32de7773d0c4"),
            Entry("base", "config.json", "Qwen/Qwen3-VL-2B-Instruct", "89644892e4d85e24eaac8bacfd4f463576704203", 1505L, "bec4b3d446efa05807365c9e1cec03ac590836879d02f3a6da879971154bdd3b"),
            Entry("base", "generation_config.json", "Qwen/Qwen3-VL-2B-Instruct", "89644892e4d85e24eaac8bacfd4f463576704203", 269L, "1e241830b48b397cb0900101421df5450baddc7adf01e5fc86b5615865f3bae4"),
            Entry("base", "model.safetensors", "Qwen/Qwen3-VL-2B-Instruct", "89644892e4d85e24eaac8bacfd4f463576704203", 4255140312L, "7de1838c87a5349b016c26a1c3f7d2bc400a3d485f95ef39a7059ffd734977a0"),
            Entry("base", "preprocessor_config.json", "Qwen/Qwen3-VL-2B-Instruct", "89644892e4d85e24eaac8bacfd4f463576704203", 390L, "27225450ac9c6529872ee1924fcb0962ff5634834f817040f444118116f4e516"),
            Entry("base", "tokenizer.json", "Qwen/Qwen3-VL-2B-Instruct", "89644892e4d85e24eaac8bacfd4f463576704203", 7032403L, "a5d85b6dcc535e6b93115a9ef287e6132fdbf30270da6218194ba742261173c7"),
            Entry("base", "tokenizer_config.json", "Qwen/Qwen3-VL-2B-Instruct", "89644892e4d85e24eaac8bacfd4f463576704203", 10868L, "c2da771801886ad9ae98181793ffd3dfb7f1af30f6f7c6a4e15d7dbba52e2399"),
            Entry("base", "video_preprocessor_config.json", "Qwen/Qwen3-VL-2B-Instruct", "89644892e4d85e24eaac8bacfd4f463576704203", 385L, "7768af27c1fafa9cc9011c1dc20067e03f8915e03b63504550e11d5066986d13"),
            Entry("base", "vocab.json", "Qwen/Qwen3-VL-2B-Instruct", "89644892e4d85e24eaac8bacfd4f463576704203", 2776833L, "ca10d7e9fb3ed18575dd1e277a2579c16d108e32f27439684afa0e10b1440910"),
            Entry("locus", "locus_config.json", "MTalha2001/LOCUS-2B", "4d757365507de03cd9e95a551c741d3634e82c6d", 530L, "9aabc6ac30d622a12144f3a958492c3adb9571a9849529789eca7ad50d5d773f"),
            Entry("locus", "model.safetensors", "MTalha2001/LOCUS-2B", "4d757365507de03cd9e95a551c741d3634e82c6d", 3495779524L, "95a3d4f02306e01ad6df362c686a93c62029047d6de1965db35207e914e3f2bb"),
        ), "{\"schema\":1,\"format\":\"RippleLocusOriginalOverlay\",\"layoutVersion\":1,\"model\":\"LOCUS-2B\",\"tensorSelection\":\"locus.weights-before-base-vision-v1\",\"files\":[{\"group\":\"base\",\"file\":\"chat_template.json\",\"repo\":\"Qwen/Qwen3-VL-2B-Instruct\",\"revision\":\"89644892e4d85e24eaac8bacfd4f463576704203\",\"bytes\":5502,\"sha256\":\"6f8a6a55027e3da5160105556cda5dd69f6423f1c32645f6730d32de7773d0c4\"},{\"group\":\"base\",\"file\":\"config.json\",\"repo\":\"Qwen/Qwen3-VL-2B-Instruct\",\"revision\":\"89644892e4d85e24eaac8bacfd4f463576704203\",\"bytes\":1505,\"sha256\":\"bec4b3d446efa05807365c9e1cec03ac590836879d02f3a6da879971154bdd3b\"},{\"group\":\"base\",\"file\":\"generation_config.json\",\"repo\":\"Qwen/Qwen3-VL-2B-Instruct\",\"revision\":\"89644892e4d85e24eaac8bacfd4f463576704203\",\"bytes\":269,\"sha256\":\"1e241830b48b397cb0900101421df5450baddc7adf01e5fc86b5615865f3bae4\"},{\"group\":\"base\",\"file\":\"model.safetensors\",\"repo\":\"Qwen/Qwen3-VL-2B-Instruct\",\"revision\":\"89644892e4d85e24eaac8bacfd4f463576704203\",\"bytes\":4255140312,\"sha256\":\"7de1838c87a5349b016c26a1c3f7d2bc400a3d485f95ef39a7059ffd734977a0\"},{\"group\":\"base\",\"file\":\"preprocessor_config.json\",\"repo\":\"Qwen/Qwen3-VL-2B-Instruct\",\"revision\":\"89644892e4d85e24eaac8bacfd4f463576704203\",\"bytes\":390,\"sha256\":\"27225450ac9c6529872ee1924fcb0962ff5634834f817040f444118116f4e516\"},{\"group\":\"base\",\"file\":\"tokenizer.json\",\"repo\":\"Qwen/Qwen3-VL-2B-Instruct\",\"revision\":\"89644892e4d85e24eaac8bacfd4f463576704203\",\"bytes\":7032403,\"sha256\":\"a5d85b6dcc535e6b93115a9ef287e6132fdbf30270da6218194ba742261173c7\"},{\"group\":\"base\",\"file\":\"tokenizer_config.json\",\"repo\":\"Qwen/Qwen3-VL-2B-Instruct\",\"revision\":\"89644892e4d85e24eaac8bacfd4f463576704203\",\"bytes\":10868,\"sha256\":\"c2da771801886ad9ae98181793ffd3dfb7f1af30f6f7c6a4e15d7dbba52e2399\"},{\"group\":\"base\",\"file\":\"video_preprocessor_config.json\",\"repo\":\"Qwen/Qwen3-VL-2B-Instruct\",\"revision\":\"89644892e4d85e24eaac8bacfd4f463576704203\",\"bytes\":385,\"sha256\":\"7768af27c1fafa9cc9011c1dc20067e03f8915e03b63504550e11d5066986d13\"},{\"group\":\"base\",\"file\":\"vocab.json\",\"repo\":\"Qwen/Qwen3-VL-2B-Instruct\",\"revision\":\"89644892e4d85e24eaac8bacfd4f463576704203\",\"bytes\":2776833,\"sha256\":\"ca10d7e9fb3ed18575dd1e277a2579c16d108e32f27439684afa0e10b1440910\"},{\"group\":\"locus\",\"file\":\"locus_config.json\",\"repo\":\"MTalha2001/LOCUS-2B\",\"revision\":\"4d757365507de03cd9e95a551c741d3634e82c6d\",\"bytes\":530,\"sha256\":\"9aabc6ac30d622a12144f3a958492c3adb9571a9849529789eca7ad50d5d773f\"},{\"group\":\"locus\",\"file\":\"model.safetensors\",\"repo\":\"MTalha2001/LOCUS-2B\",\"revision\":\"4d757365507de03cd9e95a551c741d3634e82c6d\",\"bytes\":3495779524,\"sha256\":\"95a3d4f02306e01ad6df362c686a93c62029047d6de1965db35207e914e3f2bb\"}]}\n", true).also { check(it.identity == "aeab7adad5996af68f623c03ac1ff6c2c33870eb708767cdc6582a32e898eca2") }

        /** Tiny fixtures keep the exact production names and fixed URLs, but cannot reach JNI. */
        internal fun fixture(payloads: Map<String, ByteArray>): LocusOriginalModelPlan {
            check(BuildConfig.DEBUG) { "Model fixtures are unavailable in release builds." }
            require(payloads.keys == LOCUS_2B.entries.map { it.group + "/" + it.name }.toSet())
            val entries = LOCUS_2B.entries.map { original ->
                val bytes = requireNotNull(payloads[original.group + "/" + original.name])
                original.copy(bytes = bytes.size.toLong(), sha256 = sha256(bytes))
            }
            val fixture = "RippleLocusFixtureOriginalOverlay-v1\n" + entries.joinToString("\n") {
                "${it.group}/${it.name}:${it.bytes}:${it.sha256}"
            }
            return LocusOriginalModelPlan(entries, fixture, false)
        }

        internal fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
