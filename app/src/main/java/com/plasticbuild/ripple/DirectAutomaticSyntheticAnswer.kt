package com.plasticbuild.ripple

/** Closed fixed fixtures, unrelated to a user's prompts or protected-instruction answer guard. */
internal object DirectAutomaticSyntheticAnswer {
    const val SYSTEM = "Answer the fixed test question briefly and plainly."
    fun question(photo: Boolean) = if (photo) "Name the solid color of this image in one word."
        else "What is the capital of France? Answer in one word."
    fun accepted(photo: Boolean, text: String): Boolean {
        if (text.length !in 1..128) return false
        val answer = text.trim().lowercase(java.util.Locale.ROOT).removeSuffix(".").trim()
        return answer in if (photo) setOf("red", "the image is red", "the color is red", "red color")
            else setOf("paris", "the capital of france is paris", "paris is the capital of france")
    }
}
