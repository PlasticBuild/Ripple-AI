package com.plasticbuild.ripple

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.PersistableBundle
import com.plasticbuild.ripple.MainActivity
import com.plasticbuild.ripple.R
import java.io.IOException

internal enum class HomeShortcutResult { REQUESTED, UPDATED, UNSUPPORTED }

/** Updates only our modern pinned shortcut. Legacy launcher tiles remain launcher/user-owned. */
internal object LauncherHomeShortcut {
    internal const val ID = "ripple-home-icon-v1"
    private const val OWNER = "ripple_home_icon"
    internal const val ICON_CHOICE = "ripple_icon_choice"

    internal fun icon(context: Context, choice: LauncherIconChoice): Icon =
        Icon.createWithResource(context, choice.resource)

    internal fun info(context: Context, choice: LauncherIconChoice): ShortcutInfo {
        require(choice in LauncherIconChoice.choices)
        return ShortcutInfo.Builder(context, ID)
            // ShortcutManager requires a launcher activity here. Its launch
            // intent targets the permanently enabled MainActivity directly.
            .setActivity(choice.component(context))
            .setShortLabel(context.getString(R.string.app_name))
            .setLongLabel(context.getString(R.string.app_name))
            .setIcon(icon(context, choice))
            .setIntent(MainActivity.homeIntent(context).setAction(Intent.ACTION_MAIN))
            .setExtras(PersistableBundle().apply { putBoolean(OWNER, true); putString(ICON_CHOICE, choice.id) })
            .build()
    }

    private fun owned(context: Context, shortcut: ShortcutInfo): Boolean =
        shortcut.id == ID && shortcut.`package` == context.packageName &&
            shortcut.extras?.getBoolean(OWNER, false) == true && !shortcut.isImmutable

    /** Worker-thread operation: platform shortcut queries/updates can take time. Never pins automatically. */
    fun updatePinned(context: Context, choice: LauncherIconChoice): Boolean {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return false
        val pinned = manager.pinnedShortcuts.firstOrNull { owned(context, it) } ?: return false
        if (!manager.updateShortcuts(listOf(info(context, choice)))) return false
        // Alias replacement can retire the previous launcher activity. Repair
        // only our shortcut after retargeting it to the newly enabled alias.
        if (!pinned.isEnabled && pinned.disabledReason == ShortcutInfo.DISABLED_REASON_BY_APP)
            manager.enableShortcuts(listOf(ID))
        return true
    }

    /** Explicit settings-button action; Android's launcher owns confirmation of a new home-screen tile. */
    fun request(context: Context, choice: LauncherIconChoice): HomeShortcutResult {
        if (LauncherIconSettings.current(context) != choice)
            throw IOException("The selected icon changed. Tap the home screen button again.")
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return HomeShortcutResult.UNSUPPORTED
        manager.pinnedShortcuts.firstOrNull { it.id == ID }?.let { existing ->
            if (!owned(context, existing)) throw IOException("This home screen shortcut can't be updated. Add Ripple from your app drawer instead.")
            if (!updatePinned(context, choice)) throw IOException("Your launcher is busy. Try updating the home screen icon again shortly.")
            return HomeShortcutResult.UPDATED
        }
        if (!manager.isRequestPinShortcutSupported) return HomeShortcutResult.UNSUPPORTED
        return if (manager.requestPinShortcut(info(context, choice), null)) HomeShortcutResult.REQUESTED
        else HomeShortcutResult.UNSUPPORTED
    }
}
