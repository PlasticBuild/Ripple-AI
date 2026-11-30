/* Copyright (C) 2025 AKS-Labs. Custom reconstruction of v28. GPL-3.0-or-later. */
package com.plasticbuild.ripple

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import com.plasticbuild.ripple.ui.HomeApp
import com.plasticbuild.ripple.ui.FirstRunSetup
import com.plasticbuild.ripple.ui.theme.RippleTheme
import com.plasticbuild.ripple.SettingsSession
import com.plasticbuild.ripple.SettingsWindow
import com.plasticbuild.ripple.ThemeSupport
import com.plasticbuild.ripple.HomeLauncherActions
class MainActivity : ComponentActivity() {
    companion object {
        private const val OPEN_SETTINGS = "OPEN_SETTINGS"
        private const val OPEN_HOME = "OPEN_HOME"
        private const val OPEN_LOCAL_AI = "OPEN_LOCAL_AI"
        private const val LAUNCHER_REQUEST_ID = "ripple.launcher_request_id"
        private const val LAUNCHER_REQUEST_ACTION = "ripple.launcher_request_action"
        fun homeIntent(context: Context) = Intent(context, MainActivity::class.java)
            .putExtra(OPEN_HOME, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        fun settingsIntent(context: Context) = Intent(context, MainActivity::class.java)
            .putExtra(OPEN_SETTINGS, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        fun modelSettingsIntent(context: Context) = settingsIntent(context).putExtra(OPEN_LOCAL_AI, true)
        private fun destination(intent: Intent): String = HomeLauncherActions.destination(intent) ?: if (intent.getBooleanExtra(OPEN_LOCAL_AI, false)) "assistant"
            else if (intent.getBooleanExtra(OPEN_SETTINGS, false)) "settings" else "home"
    }
    private var settingsWindow: SettingsWindow? = null
    private var chatTaskToken: String? = null
    private var launcherRequestId: String? = null
    private var launcherRequestAction: String? = null
    private val settingsRequest = mutableIntStateOf(0)
    private val requestedScreen = mutableStateOf("home")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DebugDiagnostics.record(this, DiagnosticEvent.APP_START)
        com.plasticbuild.ripple.WakeWordRuntime.initialize(this)
        val firstRunSetup = com.plasticbuild.ripple.FirstRunSetupPreferences.prepare(this)
        chatTaskToken = com.plasticbuild.ripple.MainChatTaskSession.enter(this, savedInstanceState)
        // Repair only an interrupted legacy launcher-icon switch; the activity itself stays enabled.
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { com.plasticbuild.ripple.LauncherIconSettings.reconcile(applicationContext) }
        }
        ThemeSupport.initialize(this)
        settingsWindow = SettingsWindow.install(this)
        val restoredAction = savedInstanceState?.getString(LAUNCHER_REQUEST_ACTION)?.takeIf {
            it == HomeLauncherActions.ACTION_CAMERA || it == HomeLauncherActions.ACTION_CHAT
        }
        val restoredId = savedInstanceState?.getString(LAUNCHER_REQUEST_ID)?.takeIf {
            runCatching { java.util.UUID.fromString(it).toString() == it }.getOrDefault(false)
        }
        val initialScreen = if (restoredAction != null && restoredId != null) "chat" else destination(intent)
        if (restoredAction != null && restoredId != null) handleLauncherAction(intent, restoredId, restoredAction)
        else if (savedInstanceState == null) handleLauncherAction(intent)
        setContent {
            var setupVisible by rememberSaveable { mutableStateOf(firstRunSetup) }
            LaunchedEffect(firstRunSetup) { if (!firstRunSetup) setupVisible = false }
            RippleTheme {
                if (setupVisible) FirstRunSetup(onFinished = { setupVisible = false })
                else HomeApp(initialScreen, settingsRequest.intValue, requestedScreen.value)
            }
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (HomeLauncherActions.destination(intent) != null || intent.getBooleanExtra(OPEN_SETTINGS, false) || intent.getBooleanExtra(OPEN_HOME, false)) {
            HomeLauncherActions.cancelLauncherRequest()
            launcherRequestId = null; launcherRequestAction = null
            requestedScreen.value = destination(intent)
            settingsRequest.intValue++
        }
        handleLauncherAction(intent)
    }
    private fun handleLauncherAction(launchIntent: Intent, restoredId: String? = null, restoredAction: String? = null) {
        val action = restoredAction ?: launchIntent.action ?: return
        if (action !in setOf(HomeLauncherActions.ACTION_CAMERA, HomeLauncherActions.ACTION_CHAT)) return
        // The token survives rotation; consuming the Intent prevents a completed
        // camera handoff from launching again when its result recreates the host.
        launchIntent.action = Intent.ACTION_MAIN
        val id = restoredId ?: java.util.UUID.randomUUID().toString()
        launcherRequestId = id; launcherRequestAction = action
        HomeLauncherActions.beginLauncherRequest(applicationContext, id, action)
    }
    override fun onResume() {
        super.onResume()
        RippleAccessibilityService.setSettingsVisible(this, false)
    }
    override fun onPause() {
        RippleAccessibilityService.setSettingsVisible(this, false)
        super.onPause()
    }
    override fun onStop() {
        com.plasticbuild.ripple.LumoSupport.flushHome(this)
        super.onStop()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        chatTaskToken?.let { outState.putString(com.plasticbuild.ripple.MainChatTaskSession.STATE_TOKEN, it) }
        if (HomeLauncherActions.requestInProgress(launcherRequestId)) {
            outState.putString(LAUNCHER_REQUEST_ID, launcherRequestId)
            outState.putString(LAUNCHER_REQUEST_ACTION, launcherRequestAction)
        }
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() {
        if (isFinishing && !isChangingConfigurations) launcherRequestId?.let(HomeLauncherActions::cancelLauncherRequest)
        com.plasticbuild.ripple.MainChatTaskSession.finish(this, chatTaskToken)
        settingsWindow?.release()
        settingsWindow = null
        super.onDestroy()
    }
}

