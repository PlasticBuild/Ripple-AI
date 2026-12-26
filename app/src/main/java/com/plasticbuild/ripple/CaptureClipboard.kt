package com.plasticbuild.ripple

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.PersistableBundle
import android.widget.Toast
import com.plasticbuild.ripple.data.BitmapRepository

/** Explicit capture copy actions only. Never read or restore the user's existing clipboard. */
internal object CaptureClipboard {
    @JvmStatic fun plainText(label: String, value: String, sensitive: Boolean): ClipData =
        ClipData.newPlainText(label, value).apply {
            if (sensitive) description.extras = PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }

    @JvmStatic fun write(context: Context, label: String, value: String, sensitive: Boolean): Boolean {
        if (value.isEmpty()) return false
        return try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
            clipboard.setPrimaryClip(plainText(label, value, sensitive || GhostPreferences.keepOn(context)))
            true
        } catch (_: Exception) {
            // A missing service, policy denial or rejected binder transaction leaves the tool usable.
            false
        }
    }

    fun copySelection(context: Context, image: Bitmap, label: String, value: String, privateCapture: Boolean): Boolean {
        // Privacy is sticky for the frozen image, even if Ghost is turned off again.
        val sensitive = privateCapture || !BitmapRepository.captureIsPublic(image)
        if (image.isRecycled || !write(context, label, value, sensitive)) {
            Toast.makeText(context, "Could not copy this selection. Try again.", Toast.LENGTH_SHORT).show()
            return false
        }
        BitmapRepository.acceptCopyText(image)
        return true
    }

    fun copyReply(context: Context, reply: String, ghost: Boolean) {
        val copied = write(context, "Ripple reply", reply, ghost)
        Toast.makeText(context, if (copied) "Reply copied" else "Could not copy this reply. Try again.", Toast.LENGTH_SHORT).show()
    }

    /** Any code can carry a password, token or contact. A code copy never opts into snapshot saving. */
    fun copyCode(context: Context, label: String, value: String, success: String) {
        val copied = write(context, label, value, sensitive = true)
        Toast.makeText(context, if (copied) success else "Could not copy this item. Try again.", Toast.LENGTH_SHORT).show()
    }
}
