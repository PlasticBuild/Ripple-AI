package com.plasticbuild.ripple

import android.content.Context

/**
 * Build 60 turns "Finish replies in background" on by default. That path waits for the real
 * ChatResponseService, which Robolectric never starts. Conversation fixtures that test foreground
 * routing pin the stored choice to Off explicitly (the production default stays true). Dedicated
 * background/default tests set the preference themselves and do not use this.
 */
internal object ForegroundReplyFixture {
    fun pin(context: Context) {
        check(context.getSharedPreferences("circle_custom", 0).edit()
            .putBoolean(BackgroundResponseSettings.KEY, false).commit())
    }
}
