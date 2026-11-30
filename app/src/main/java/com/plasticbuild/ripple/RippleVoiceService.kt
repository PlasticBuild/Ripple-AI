/*
 *
 *  * Copyright (C) 2025 AKS-Labs (original author)
 *  *
 *  * This program is free software: you can redistribute it and/or modify
 *  * it under the terms of the GNU General Public License as published by
 *  * the Free Software Foundation, either version 3 of the License, or
 *  * (at your option) any later version.
 *  *
 *  * This program is distributed in the hope that it will be useful,
 *  * but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  * GNU General Public License for more details.
 *  *
 *  * You should have received a copy of the GNU General Public License
 *  * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 */

package com.plasticbuild.ripple

import android.service.voice.VoiceInteractionService

/**
 * Main VoiceInteractionService
 * This makes the app appear in Android's assistant selection settings.
 * The actual assist handling is done by AssistSessionService.
 */
class RippleVoiceService : VoiceInteractionService() {
    private var destroyed = false
    override fun onLaunchVoiceAssistFromKeyguard() {
        val request = com.plasticbuild.ripple.AssistantLaunchCapture.begin()
        com.plasticbuild.ripple.AssistantLaunchCapture.completeWithoutScreenshot(request)
        try { startActivity(com.plasticbuild.ripple.AssistantActivity.intent(this, request)) }
        catch (_: Exception) { com.plasticbuild.ripple.AssistantLaunchCapture.close(request) }
    }

    override fun onReady() {
        super.onReady()
        if (!destroyed) com.plasticbuild.ripple.WakeWordRuntime.bindVoiceService(this)
        android.util.Log.d("RippleVoiceService", "VoiceService Ready")
    }

    override fun onShutdown() {
        com.plasticbuild.ripple.WakeWordRuntime.unbindVoiceService(this)
        super.onShutdown()
        android.util.Log.d("RippleVoiceService", "VoiceService Shutdown")
    }

    override fun onDestroy() {
        destroyed = true
        com.plasticbuild.ripple.WakeWordRuntime.unbindVoiceService(this)
        super.onDestroy()
    }
}
