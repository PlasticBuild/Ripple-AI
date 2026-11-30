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

import android.content.Context
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.app.assist.AssistContent
import android.app.assist.AssistStructure
import android.app.KeyguardManager
import android.os.Handler
import android.os.Looper
import com.plasticbuild.ripple.AssistantActivity
import com.plasticbuild.ripple.AssistantLaunchCapture

class AssistSessionService : VoiceInteractionSessionService() {

    override fun onCreate() {
        super.onCreate()
        android.util.Log.d("AssistSessionService", "Service onCreate")
    }

    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        android.util.Log.d("AssistSessionService", "onNewSession created")
        return RippleVoiceSession(this)
    }

    inner class RippleVoiceSession(context: Context) : VoiceInteractionSession(context) {
        private val handler = Handler(Looper.getMainLooper())
        private var requestId: String? = null
        private var timeout: Runnable? = null
        private val pendingScreenshots = java.util.ArrayDeque<String>()

        override fun onShow(args: Bundle?, showFlags: Int) {
            super.onShow(args, showFlags)
            android.util.Log.d("AssistSessionService", "onShow called with flags: $showFlags")

            // Ensure our session window doesn't intercept target app touches
            window?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            window?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            
            // Show the assistant even if Android does not grant screenshot access.
            val id = AssistantLaunchCapture.begin()
            requestId = id
            timeout?.let(handler::removeCallbacks)
            val locked = context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true
            val expectsScreenshot = !locked && showFlags and SHOW_WITH_SCREENSHOT != 0
            if (expectsScreenshot) pendingScreenshots.addLast(id)
            try {
                context.startActivity(AssistantActivity.intent(context, id))
                if (!expectsScreenshot) {
                    AssistantLaunchCapture.completeWithoutScreenshot(id)
                    finish()
                } else {
                    // A missing/blocked screenshot must never leave an invisible session behind.
                    timeout = Runnable {
                        if (requestId == id) { AssistantLaunchCapture.completeWithoutScreenshot(id); finish() }
                    }.also { handler.postDelayed(it, 1_500) }
                }
            } catch (failure: Exception) {
                AssistantLaunchCapture.close(id)
                finish()
                android.util.Log.w("AssistSessionService", "Assistant could not open", failure)
            }
        }

        override fun onHandleAssist(data: Bundle?, structure: AssistStructure?, content: AssistContent?) {
            super.onHandleAssist(data, structure, content)
            android.util.Log.d("AssistSessionService", "onHandleAssist called")
        }

        override fun onHandleScreenshot(screenshot: android.graphics.Bitmap?) {
            super.onHandleScreenshot(screenshot)
            android.util.Log.d("AssistSessionService", "onHandleScreenshot received, bitmap null? ${screenshot == null}")
            
            val id = pendingScreenshots.pollFirst() ?: return
            if (context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != true)
                AssistantLaunchCapture.deliver(context, id, screenshot)
            else AssistantLaunchCapture.completeWithoutScreenshot(id)
            if (id == requestId) { timeout?.let(handler::removeCallbacks); timeout = null; finish() }
        }

        override fun onDestroy() {
            timeout?.let(handler::removeCallbacks); timeout = null
            pendingScreenshots.clear()
            super.onDestroy()
        }
    }
}
