package com.plasticbuild.ripple

import com.plasticbuild.ripple.BuildConfig

/** App identity comes from this installed release, independently of user prompt edits or AI models. */
internal object AssistantBuildContext {
    val releaseName: String get() = BuildConfig.VERSION_NAME
    val instruction: String get() = "Ripple app release: $releaseName. This is the installed app build, not the selected AI model or provider version."
    private val appQuestion = Regex("\\b(?:ripple|this app|installed app)\\b", RegexOption.IGNORE_CASE)
    private val releaseQuestion = Regex("\\b(?:version|build|release)\\b", RegexOption.IGNORE_CASE)

    /** Identity is relevant only to an explicit app-version question, never screen reference data. */
    fun forQuestion(question: String): String? = question.takeIf {
        it.length in 1..1600 && it.none(Char::isISOControl) &&
            appQuestion.containsMatchIn(it) && releaseQuestion.containsMatchIn(it)
    }?.let { instruction }
}
