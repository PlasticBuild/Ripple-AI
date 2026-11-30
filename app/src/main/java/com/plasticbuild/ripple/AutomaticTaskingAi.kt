package com.plasticbuild.ripple

/** Interpreter selection only. It cannot select a tool, answer provider or grant a send. */
internal sealed interface AutomaticTaskingAi {
    data object LocalFast : AutomaticTaskingAi
    data class Online(val providerId: String) : AutomaticTaskingAi
}

internal data class AutomaticTaskingAiChoice(val selection: AutomaticTaskingAi, val title: String)

internal sealed interface AutomaticTaskingAiAdmission {
    data object Skip : AutomaticTaskingAiAdmission
    data object LocalFast : AutomaticTaskingAiAdmission
    data object Unavailable : AutomaticTaskingAiAdmission
    data object Blocked : AutomaticTaskingAiAdmission
    data class NeedsApproval(val provider: ProviderRecord) : AutomaticTaskingAiAdmission
    data class Online(val provider: ProviderRecord) : AutomaticTaskingAiAdmission
}

/** Pure selection guard. Actual owned per-request permission must be checked by the caller again. */
internal object AutomaticTaskingAiPolicy {
    fun choices(records: List<ProviderRecord>): List<AutomaticTaskingAiChoice> =
        listOf(AutomaticTaskingAiChoice(AutomaticTaskingAi.LocalFast, "Fast (smallest local model)")) +
            records.filter { it.enabled && it.kind != ProviderKind.LOCAL && ProviderRegistry.validId(it.id) }
                .distinctBy { it.id }.map { AutomaticTaskingAiChoice(AutomaticTaskingAi.Online(it.id), it.title) }

    fun admit(selection: AutomaticTaskingAi, eligibleAutomatic: Boolean, localOnly: Boolean,
              ghost: Boolean, records: List<ProviderRecord>, approvedProviderId: String? = null): AutomaticTaskingAiAdmission {
        if (!eligibleAutomatic) return AutomaticTaskingAiAdmission.Skip
        if (selection == AutomaticTaskingAi.LocalFast) return AutomaticTaskingAiAdmission.LocalFast
        if (localOnly || ghost) return AutomaticTaskingAiAdmission.Blocked
        val id = (selection as AutomaticTaskingAi.Online).providerId
        val matches = records.filter { it.id == id }
        val record = matches.singleOrNull()?.takeIf { it.enabled && it.kind != ProviderKind.LOCAL && ProviderRegistry.validId(it.id) }
            ?: return AutomaticTaskingAiAdmission.Unavailable
        return if (approvedProviderId == id) AutomaticTaskingAiAdmission.Online(record)
            else AutomaticTaskingAiAdmission.NeedsApproval(record)
    }
}
