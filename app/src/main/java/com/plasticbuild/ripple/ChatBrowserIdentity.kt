package com.plasticbuild.ripple

/** Stable ordinary-chat identity, independent of titles, provider and the selected workspace. */
internal object ChatBrowserIdentity {
    fun key(workspace: WorkspaceId, chatId: String): String {
        require(chatId.isNotBlank())
        return "${workspace.value.length}:${workspace.value}${chatId.length}:$chatId"
    }
}
