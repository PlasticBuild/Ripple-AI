package com.plasticbuild.ripple

/** Current-turn display metadata, never a saved message or a source of routing authority. */
internal enum class LocalModelExecutionPhase(val title: String) {
    ROUTING("Task router"), ANSWER("Answer model"), DECISION("Help decision model")
}

internal data class LocalModelExecution(
    val phase: LocalModelExecutionPhase,
    val name: String,
    val variant: String,
    val revision: String,
) {
    fun valid(): Boolean = listOf(name, variant).all { value ->
        value.isNotBlank() && value.length <= 160 && value.none(Char::isISOControl) &&
            !value.contains('/') && !value.contains('\\') && !value.contains("://")
    } && revision.matches(Regex("[a-f0-9]{40}|[a-f0-9]{64}"))

    companion object {
        fun builtin(route: ResolvedLocalModel, phase: LocalModelExecutionPhase = LocalModelExecutionPhase.ANSWER) =
            LocalModelExecution(phase, route.profile.modelName, route.profile.files.first().name,
                route.profile.revision).also { require(it.valid()) }

        /** Imported packs have no catalog-verified model name; their weight hash identifies exact bytes. */
        fun imported(record: ImportedLocalModel, phase: LocalModelExecutionPhase = LocalModelExecutionPhase.ANSWER) =
            LocalModelExecution(phase, "Imported model", record.name.map { character ->
                if (character.isISOControl() || character == '/' || character == '\\' || character == ':') ' ' else character
            }.joinToString("").trim().take(160).ifBlank { "User-imported GGUF" },
                record.modelSha256).also { require(it.valid()) }
    }
}
