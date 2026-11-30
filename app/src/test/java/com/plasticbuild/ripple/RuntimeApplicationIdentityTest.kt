package com.plasticbuild.ripple

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.core.content.FileProvider
import com.plasticbuild.ripple.BuildConfig
import com.plasticbuild.ripple.RippleAccessibilityService
import com.plasticbuild.ripple.RippleVoiceService
import com.plasticbuild.ripple.R
import com.plasticbuild.ripple.ui.components.LensLaunchResult
import com.plasticbuild.ripple.ui.components.searchWithGoogleLens
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLog
import org.robolectric.util.ReflectionHelpers
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [RuntimeApplicationIdentityTest.HostPathStrategy::class])
class RuntimeApplicationIdentityTest {
    // AndroidX's literal '/' root check runs on Windows java.io.File in host tests.
    // Keep real provider parsing/URI generation, normalizing only that check.
    @Implements(className = "androidx.core.content.FileProvider\$SimplePathStrategy", isInAndroidSdk = false)
    class HostPathStrategy {
        @Implementation fun belongsToRoot(filePath: String, rootPath: String): Boolean =
            filePath.replace('\\', '/').startsWith(rootPath.replace('\\', '/').trimEnd('/') + "/")
    }
    private val app get() = RuntimeEnvironment.getApplication()
    private fun renamed() = object : ContextWrapper(app) { override fun getPackageName() = "org.test.ripple.sandbox" }

    @Test fun accessibilityStatusUsesRuntimeAppIdAndActualServiceClassIndependently() {
        val context = renamed()
        Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ComponentName(context, RippleAccessibilityService::class.java).flattenToString())
        assertTrue(SettingsSession.accessibilityEnabled(context))
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "${context.packageName}/${context.packageName}.RippleAccessibilityService")
        assertFalse(SettingsSession.accessibilityEnabled(context))
    }

    @Test fun assistantStatusDoesNotConstructServiceClassFromApplicationId() {
        val context = renamed()
        Settings.Secure.putString(context.contentResolver, "voice_interaction_service",
            ComponentName(context, RippleVoiceService::class.java).flattenToString())
        assertTrue(SettingsSession.assistantEnabled(context))
        Settings.Secure.putString(context.contentResolver, "voice_interaction_service",
            "${context.packageName}/${context.packageName}.RippleVoiceService")
        assertFalse(SettingsSession.assistantEnabled(context))
    }

    @Test fun lensShareUsesInstalledAppFileProviderAndReadGrant() {
        var launched: Intent? = null
        val context = object : ContextWrapper(app) {
            override fun getPackageName() = BuildConfig.APPLICATION_ID
            override fun startActivity(intent: Intent) { launched = Intent(intent) }
        }
        // AGP's host-test manifest contains dependencies, not the app's provider.
        // Install its real paths metadata; no Google Lens app is installed here.
        shadowOf(app.packageManager).addOrUpdateProvider(ProviderInfo().apply {
            name = FileProvider::class.java.name
            packageName = context.packageName
            authority = context.packageName + ".fileprovider"
            applicationInfo = app.applicationInfo
            exported = false
            grantUriPermissions = true
            metaData = Bundle().apply { putInt("android.support.FILE_PROVIDER_PATHS", R.xml.file_paths) }
        })
        val roots = ReflectionHelpers.getStaticField<MutableMap<String, Any>>(FileProvider::class.java, "sCache")
        synchronized(roots) { roots.clear() }
        val file = File(app.cacheDir, "identity-lens-test.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        try {
            val result = searchWithGoogleLens(Uri.fromFile(file), context)
            assertEquals(ShadowLog.getLogsForTag("GoogleLensHelper").joinToString("\n") { it.msg },
                LensLaunchResult.LAUNCHED_DIRECTLY, result)
            val intent = requireNotNull(launched)
            val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            assertEquals("${BuildConfig.APPLICATION_ID}.fileprovider", uri?.authority)
            assertEquals("com.google.ar.lens", intent.`package`)
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(uri, intent.clipData?.getItemAt(0)?.uri)
        } finally {
            file.delete()
            synchronized(roots) { roots.clear() }
        }
    }
}
