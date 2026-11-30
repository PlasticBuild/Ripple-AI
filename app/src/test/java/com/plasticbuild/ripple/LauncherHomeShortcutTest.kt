package com.plasticbuild.ripple

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Icon
import com.plasticbuild.ripple.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LauncherHomeShortcutTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(ShortcutManager::class.java)
    private fun stored() = manager.pinnedShortcuts.single { it.id == LauncherHomeShortcut.ID }

    @Test fun bothHomeIconDesignsUseOneStableShortcutAndExplicitPermanentActivity() {
        LauncherIconChoice.choices.forEach { choice ->
            val info = LauncherHomeShortcut.info(app, choice)
            val intent = requireNotNull(info.intent)
            assertEquals(LauncherHomeShortcut.ID, info.id)
            assertEquals(app.packageName, info.`package`)
            assertEquals(choice.component(app), info.activity)
            assertEquals(ComponentName(app, MainActivity::class.java), intent.component)
            assertEquals(Intent.ACTION_MAIN, intent.action)
            assertTrue(intent.getBooleanExtra("OPEN_HOME", false))
            assertEquals(choice.id, info.extras?.getString(LauncherHomeShortcut.ICON_CHOICE))
            val icon = ReflectionHelpers.getField<Icon>(info, "mIcon")
            assertEquals(Icon.TYPE_RESOURCE, icon.type); assertEquals(choice.resource, icon.resId)
            assertTrue(icon.loadDrawable(app) is AdaptiveIconDrawable)
        }
    }

    @Test fun firstRequestAsksLauncherAndSecondUpdatesOwnedShortcutWithoutAddingAnother() {
        shadowOf(manager).setIsRequestPinShortcutSupported(true)
        assertEquals(HomeShortcutResult.REQUESTED, LauncherHomeShortcut.request(app, LauncherIconChoice.LIQUID))
        assertEquals(HomeShortcutResult.UPDATED, LauncherHomeShortcut.request(app, LauncherIconChoice.LIQUID))
        assertEquals(1, manager.pinnedShortcuts.size)
        assertEquals(LauncherHomeShortcut.ID, stored().id)
    }

    @Test fun selectingAppIconUpdatesOwnedPinnedIconWithoutRewritingOtherShortcuts() {
        LauncherHomeShortcut.request(app, LauncherIconChoice.LIQUID)
        val other = ShortcutInfo.Builder(app, "unrelated-chat-shortcut")
            .setShortLabel("Important chat").setActivity(LauncherIconChoice.LIQUID.component(app))
            .setIntent(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://example.test/private")))
            .build()
        manager.requestPinShortcut(other, null)
        LauncherIconSettings.select(app, LauncherIconChoice.CLASSIC)
        assertEquals(2, manager.pinnedShortcuts.size)
        assertEquals("classic", stored().extras?.getString(LauncherHomeShortcut.ICON_CHOICE))
        assertEquals(LauncherIconChoice.CLASSIC.component(app), stored().activity)
        val untouched = manager.pinnedShortcuts.single { it.id == other.id }
        assertEquals("Important chat", untouched.shortLabel)
        assertEquals(other.activity, untouched.activity)
        assertEquals(requireNotNull(other.intent).data, requireNotNull(untouched.intent).data)
        assertEquals(ComponentName(app, MainActivity::class.java), requireNotNull(stored().intent).component)
    }

    @Test fun iconSelectionNeverAddsAPinnedShortcutWithoutUserRequest() {
        LauncherIconSettings.select(app, LauncherIconChoice.CLASSIC)
        assertTrue(manager.pinnedShortcuts.isEmpty())
        assertTrue(manager.dynamicShortcuts.isEmpty())
    }

    @Test fun unsupportedLauncherLeavesHomeScreenUntouched() {
        shadowOf(manager).setIsRequestPinShortcutSupported(false)
        assertEquals(HomeShortcutResult.UNSUPPORTED, LauncherHomeShortcut.request(app, LauncherIconChoice.LIQUID))
        assertTrue(manager.pinnedShortcuts.isEmpty())
    }

    @Test fun shortcutWithoutOurOwnershipMarkerCannotBeClaimedOrOverwritten() {
        val other = ShortcutInfo.Builder(app, LauncherHomeShortcut.ID).setShortLabel("Keep this")
            .setIntent(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://example.test/keep"))).build()
        manager.requestPinShortcut(other, null)
        LauncherIconSettings.select(app, LauncherIconChoice.CLASSIC)
        assertEquals("Keep this", stored().shortLabel)
        assertEquals(requireNotNull(other.intent).data, requireNotNull(stored().intent).data)
        assertTrue(runCatching { LauncherHomeShortcut.request(app, LauncherIconChoice.CLASSIC) }.exceptionOrNull() is IOException)
        assertEquals("Keep this", stored().shortLabel)
    }

    @Test fun stalePickerSelectionCannotPublishTheWrongIcon() {
        LauncherIconSettings.select(app, LauncherIconChoice.CLASSIC)
        assertTrue(runCatching { LauncherHomeShortcut.request(app, LauncherIconChoice.LIQUID) }.exceptionOrNull() is IOException)
        assertTrue(manager.pinnedShortcuts.isEmpty())
    }

    @Test fun runtimeApplicationIdCanDifferFromTheCompiledClassNamespace() {
        val renamed = object : ContextWrapper(app) {
            override fun getPackageName() = "org.test.ripple.sandbox"
        }
        val info = LauncherHomeShortcut.info(renamed, LauncherIconChoice.LIQUID)
        val intent = requireNotNull(info.intent)
        assertEquals("org.test.ripple.sandbox", intent.component?.packageName)
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        assertEquals("org.test.ripple.sandbox.launcher.LiquidRipple", info.activity?.className)
        assertEquals(renamed.packageName, ReflectionHelpers.getField<Icon>(info, "mIcon").resPackage)
    }
}
