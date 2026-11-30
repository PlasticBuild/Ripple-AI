package com.plasticbuild.ripple

import android.content.ComponentCallbacks2

/** UI invisibility is not memory pressure. Only a live explicit-response lease may survive it. */
internal object LocalMemoryTrimPolicy {
    enum class Action { KEEP, LEAVE_FOREGROUND, RELEASE }

    fun action(level: Int, backgroundResponseActive: Boolean): Action = when {
        level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE -> Action.RELEASE
        level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ->
            if (backgroundResponseActive) Action.KEEP else Action.RELEASE
        level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> Action.LEAVE_FOREGROUND
        else -> Action.KEEP
    }
}
