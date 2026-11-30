package com.plasticbuild.ripple

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.drawable.AdaptiveIconDrawable
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.plasticbuild.ripple.ui.LauncherIconPicker
import com.plasticbuild.ripple.MainActivity
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Exercises installed aliases without restarting a launcher or changing actual user preferences. */
@RunWith(AndroidJUnit4::class)
class LauncherIconInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var isolated: Context
    private val prefix = "launcher-icon-ui-${UUID.randomUUID()}-"
    private val preferenceNames = mutableSetOf<String>()
    private val initialStates = linkedMapOf<ComponentName, Int>()
    private val visible = mutableStateOf(true)
    private lateinit var main: ComponentName
    private lateinit var initialChoice: LauncherIconChoice

    @Before fun prepare() {
        val host = compose.activity
        isolated = object : ContextWrapper(host) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                synchronized(preferenceNames) { preferenceNames += name }
                return host.getSharedPreferences(prefix + name, mode)
            }
        }
        main = ComponentName(host, MainActivity::class.java)
        initialChoice = LauncherIconSettings.current(host)
        (LauncherIconChoice.entries.map { it.component(host) } + main).forEach {
            initialStates[it] = host.packageManager.getComponentEnabledSetting(it)
        }
    }

    @After fun cleanup() {
        try {
            compose.runOnUiThread { visible.value = false }
            compose.waitForIdle() // Dispose the picker before restoring process-global aliases.
        } finally {
            try {
                restoreOverrides()
                LauncherHomeShortcut.updatePinned(compose.activity, initialChoice)
            } finally {
                synchronized(preferenceNames) { preferenceNames.toList() }.forEach {
                    compose.activity.deleteSharedPreferences(prefix + it)
                }
            }
        }
    }

    private fun restoreOverrides() {
        if (initialStates.isEmpty()) return
        val manager = compose.activity.packageManager
        if (Build.VERSION.SDK_INT >= 33) {
            manager.setComponentEnabledSettings(initialStates.map { (component, state) ->
                PackageManager.ComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
            })
        } else {
            // Restore all originally enabled components first, so no interim state loses the launcher.
            val enabledFirst = initialStates.entries.sortedBy { (component, state) ->
                if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
                    state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT &&
                    (component == LauncherIconChoice.LIQUID.component(compose.activity) || component == main)) 0 else 1
            }
            enabledFirst.forEach { (component, state) ->
                manager.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
            }
        }
        initialStates.forEach { (component, state) -> assertEquals(state, manager.getComponentEnabledSetting(component)) }
    }

    @Suppress("DEPRECATION")
    private fun assertSelected(choice: LauncherIconChoice): Int {
        val manager = isolated.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(isolated.packageName)
        val resolved = manager.queryIntentActivities(intent, 0)
        assertEquals("Exactly one launcher alias must be available", 1, resolved.size)
        val result = resolved.single()
        assertEquals(choice.component(isolated).className, result.activityInfo.name)
        assertEquals(choice.resource, result.activityInfo.icon)
        assertEquals(choice.resource, result.icon)
        assertEquals("ripple", result.loadLabel(manager).toString())
        assertEquals(main.className, result.activityInfo.targetActivity)
        assertTrue(result.loadIcon(manager) is AdaptiveIconDrawable)
        assertEquals(choice, LauncherIconSettings.current(isolated))
        assertEquals(choice.id, isolated.getSharedPreferences("circle_custom", 0).getString(LauncherIconSettings.KEY, null))
        LauncherIconChoice.entries.forEach {
            val state = manager.getComponentEnabledSetting(it.component(isolated))
            val enabled = state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
                state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && it == LauncherIconChoice.LIQUID
            assertEquals(it == choice, enabled)
        }
        assertEquals("Icon switching must not alter direct MainActivity access", initialStates[main], manager.getComponentEnabledSetting(main))
        assertTrue(manager.getActivityInfo(main, 0).enabled)
        return result.icon
    }

    @Test fun installedPackageAliasesSwitchArtworkWhileMainActivityStaysEnabled() {
        val icons = LauncherIconChoice.choices.map {
            LauncherIconSettings.select(isolated, it)
            assertSelected(it)
        }
        assertEquals("The available icons resolve to different installed resources", 3, icons.toSet().size)
    }

    @Test fun pickerShowsThreeNamedChoicesWithoutRetiredRingsOrRowCaptions() {
        LauncherIconSettings.select(isolated, LauncherIconChoice.LIQUID)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme { Surface(Modifier.fillMaxSize()) {
                if (visible.value) LauncherIconPicker()
            } } }
        }
        compose.waitUntil(5_000) {
            compose.onAllNodes(isSelectable()).fetchSemanticsNodes().size == 3 &&
                compose.onAllNodesWithText(LauncherIconChoice.LIQUID.title).fetchSemanticsNodes().singleOrNull()?.config
                    ?.get(SemanticsProperties.Selected) == true
        }
        compose.onNodeWithText(LauncherIconChoice.RINGS.title).assertDoesNotExist()
        LauncherIconChoice.choices.forEach { choice ->
            val row = compose.onNodeWithText(choice.title)
            row.assertIsDisplayed().assertIsEnabled()
            assertEquals(listOf(choice.title), row.fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text })
        }
        for (choice in listOf(LauncherIconChoice.CLASSIC, LauncherIconChoice.SPLASH, LauncherIconChoice.LIQUID)) {
            compose.onNodeWithText(choice.title).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(choice.title).fetchSemanticsNodes().singleOrNull()?.config
                    ?.get(SemanticsProperties.Selected) == true
            }
            compose.onNodeWithText(choice.title).assertIsSelected().assertIsEnabled()
            assertSelected(choice)
        }
    }

    @Test fun choosingAnIconNeverOffersToCreateAnAdditionalShortcut() {
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) { MaterialTheme { Surface(Modifier.fillMaxSize()) {
                if (visible.value) LauncherIconPicker()
            } } }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Add/update home screen icon").assertDoesNotExist()
        compose.onNodeWithText("This changes Ripple's app-drawer entry.", substring = true).assertIsDisplayed()
    }

    @Test fun pinnedDescriptorKeepsExplicitMainActivityAndAndroidAdaptiveResources() {
        LauncherIconChoice.choices.forEach { choice ->
            val descriptor = LauncherHomeShortcut.info(isolated, choice)
            val intent = requireNotNull(descriptor.intent)
            assertEquals(LauncherHomeShortcut.ID, descriptor.id)
            assertEquals(main, intent.component)
            assertEquals(Intent.ACTION_MAIN, intent.action)
            assertEquals(choice.component(isolated), descriptor.activity)
            val icon = LauncherHomeShortcut.icon(isolated, choice)
            assertEquals(choice.resource, icon.resId)
            assertTrue(icon.loadDrawable(isolated) is AdaptiveIconDrawable)
        }
    }
}
