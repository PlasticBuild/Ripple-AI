package com.plasticbuild.ripple

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.VectorDrawable
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class LauncherIconSettingsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private fun active() = LauncherIconChoice.entries.filter {
        val state = context.packageManager.getComponentEnabledSetting(it.component(context))
        state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
            (state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && it == LauncherIconChoice.LIQUID)
    }
    private fun enable(choice: LauncherIconChoice, value: Boolean) = context.packageManager.setComponentEnabledSetting(
        choice.component(context), if (value) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)

    @Test @Config(sdk = [29]) fun freshInstallHasOneCurrentIconAndKeepsDirectActivityAvailable() {
        assertEquals(listOf(LauncherIconChoice.LIQUID), active())
        assertEquals(LauncherIconChoice.LIQUID, LauncherIconSettings.current(context))
        val main = ComponentName(context, com.plasticbuild.ripple.MainActivity::class.java)
        val info = context.packageManager.getActivityInfo(main, 0)
        assertTrue(info.enabled)
        assertTrue(info.exported)
        LauncherIconChoice.entries.forEach {
            val alias = context.packageManager.getActivityInfo(it.component(context), PackageManager.MATCH_DISABLED_COMPONENTS)
            assertEquals(main.className, alias.targetActivity)
            assertEquals(it.resource, alias.icon)
        }
    }

    @Test @Config(sdk = [29]) fun legacySwitchCyclesAndPersistsWithoutDisablingMainActivity() {
        listOf(LauncherIconChoice.CLASSIC, LauncherIconChoice.SPLASH, LauncherIconChoice.LIQUID).forEach {
            LauncherIconSettings.select(context, it)
            assertEquals(listOf(it), active())
            assertEquals(it, LauncherIconSettings.current(context))
            assertEquals(it.id, context.getSharedPreferences("circle_custom", 0).getString(LauncherIconSettings.KEY, null))
        }
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, context.packageManager.getComponentEnabledSetting(
            ComponentName(context, com.plasticbuild.ripple.MainActivity::class.java)))
    }

    @Test @Config(sdk = [33]) fun modernAtomicSwitchSelectsExactlyOneAlias() {
        LauncherIconSettings.select(context, LauncherIconChoice.CLASSIC)
        assertEquals(listOf(LauncherIconChoice.CLASSIC), active())
        LauncherIconSettings.select(context, LauncherIconChoice.SPLASH)
        assertEquals(listOf(LauncherIconChoice.SPLASH), active())
        LauncherIconSettings.select(context, LauncherIconChoice.LIQUID)
        assertEquals(listOf(LauncherIconChoice.LIQUID), active())
    }

    @Test @Config(sdk = [29]) fun operatingSystemSelectionWinsOverStalePreference() {
        context.getSharedPreferences("circle_custom", 0).edit().putString(LauncherIconSettings.KEY, "classic").commit()
        assertEquals(LauncherIconChoice.LIQUID, LauncherIconSettings.current(context))
        LauncherIconSettings.reconcile(context)
        assertEquals(listOf(LauncherIconChoice.LIQUID), active())
    }

    @Test @Config(sdk = [29]) fun interruptedLegacyOverlapReconcilesToSavedAvailableChoice() {
        enable(LauncherIconChoice.CLASSIC, true)
        context.getSharedPreferences("circle_custom", 0).edit().putString(LauncherIconSettings.KEY, "classic").commit()
        LauncherIconSettings.reconcile(context)
        assertEquals(listOf(LauncherIconChoice.CLASSIC), active())
    }

    @Test @Config(sdk = [29]) fun corruptedEmptySelectionRestoresDefaultLauncher() {
        LauncherIconChoice.entries.forEach { enable(it, false) }
        LauncherIconSettings.reconcile(context)
        assertEquals(listOf(LauncherIconChoice.LIQUID), active())
    }

    @Test @Config(sdk = [33]) fun classicDesignRetainsAdaptiveAndMaterialYouArtwork() {
        listOf(LauncherIconChoice.CLASSIC).forEach {
            val icon = context.getDrawable(it.resource) as AdaptiveIconDrawable
            assertTrue(icon.foreground is VectorDrawable)
            assertTrue(icon.monochrome is VectorDrawable)
            assertEquals(Color.TRANSPARENT, (icon.background as ColorDrawable).color)
        }
    }

    @Test @Config(sdk = [29, 33]) fun removedRingsSelectionMigratesWithoutLosingLauncherAccess() {
        enable(LauncherIconChoice.LIQUID, false)
        enable(LauncherIconChoice.RINGS, true)
        context.getSharedPreferences("circle_custom", 0).edit().putString(LauncherIconSettings.KEY, "rings").commit()
        LauncherIconSettings.reconcile(context)
        assertEquals(listOf(LauncherIconChoice.LIQUID), active())
        assertEquals("liquid", context.getSharedPreferences("circle_custom", 0).getString(LauncherIconSettings.KEY, null))
        assertEquals(listOf(LauncherIconChoice.LIQUID,LauncherIconChoice.SPLASH,LauncherIconChoice.CLASSIC),LauncherIconChoice.choices)
    }

    @Test @Config(sdk = [33]) fun removedAliasDoesNotOverrideAnAvailableSelectedIcon() {
        enable(LauncherIconChoice.LIQUID, false)
        enable(LauncherIconChoice.CLASSIC, true)
        enable(LauncherIconChoice.RINGS, true)
        context.getSharedPreferences("circle_custom", 0).edit().putString(LauncherIconSettings.KEY, "rings").commit()
        LauncherIconSettings.reconcile(context)
        assertEquals(listOf(LauncherIconChoice.CLASSIC), active())
    }

    @Test @Config(sdk = [29, 33, 35]) fun launcherIntentResolvesOnlyTheSelectedIconArtwork() {
        LauncherIconChoice.choices.forEach { choice ->
            LauncherIconSettings.select(context,choice)
            val intent=Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName)
            @Suppress("DEPRECATION")
            val resolved=context.packageManager.queryIntentActivities(intent,0)
            assertEquals(1,resolved.size)
            assertEquals(choice.component(context).className,resolved.single().activityInfo.name)
            assertEquals(choice.resource,resolved.single().activityInfo.icon)
            assertEquals(choice.resource,resolved.single().icon)
            val icon=resolved.single().loadIcon(context.packageManager) as AdaptiveIconDrawable
            assertTrue(if(choice!=LauncherIconChoice.SPLASH)icon.foreground is VectorDrawable else
                icon.foreground is android.graphics.drawable.BitmapDrawable)
        }
    }

    @Test @Config(sdk = [29]) fun removedChoiceCannotBeReenabledThroughTheSettingsApi() {
        assertTrue(runCatching { LauncherIconSettings.select(context,LauncherIconChoice.RINGS) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(listOf(LauncherIconChoice.LIQUID),active())
    }
}
