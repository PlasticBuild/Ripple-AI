package com.plasticbuild.ripple

import java.util.UUID

/** Stable storage identity; a display name can never select a filesystem path. */
data class WorkspaceId(val value: String) {
    init {
        require(value == "default" || runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)) {
            "Invalid workspace identifier."
        }
    }
    companion object { val DEFAULT = WorkspaceId("default") }
}

data class WorkspaceRecord(val id: WorkspaceId, val name: String, val createdAt: Long, val deleting: Boolean = false)
data class WorkspaceSelection(val enabled: Boolean, val id: WorkspaceId = WorkspaceId.DEFAULT)
data class WorkspaceState(
    val enabled: Boolean = false,
    val selected: WorkspaceId = WorkspaceId.DEFAULT,
    val records: List<WorkspaceRecord> = listOf(WorkspaceRecord(WorkspaceId.DEFAULT, "Default", 0)),
    val revision: Long = 0,
    val error: String? = null,
) {
    val active: WorkspaceId get() = if (enabled) selected else WorkspaceId.DEFAULT
    val title: String get() = records.firstOrNull { it.id == active }?.name ?: "Unavailable workspace"
}
