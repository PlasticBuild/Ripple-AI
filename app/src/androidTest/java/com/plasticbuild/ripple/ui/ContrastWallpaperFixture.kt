package com.plasticbuild.ripple.ui

import android.Manifest
import android.app.UiAutomation
import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.core.graphics.ColorUtils
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Synthetic, opt-in test fixture; all original bytes stay in private validation storage. */
internal class ContrastWallpaperFixture(
    private val context: Context,
    private val automation: UiAutomation,
    private val systemDark: Boolean,
) {
    private val manager = WallpaperManager.getInstance(context)
    private val directory = File(context.filesDir, "validation/contrast-wallpaper-${if (systemDark) "dark" else "light"}")
    private var originalSystem: ByteArray? = null
    private var originalLock: ByteArray? = null
    private var systemPixels: String? = null
    private var lockPixels: String? = null
    private var mutationAttempted = false
    val evidence = JSONObject().put("requested", true).put("backup_complete", false)
        .put("changed", false).put("restored", false).put("no_wallpaper_bytes_logged", true)

    fun provision() = withWallpaperPermissions {
        try {
            check(manager.isWallpaperSupported && manager.isSetWallpaperAllowed) { "Wallpaper changes are not available" }
            check(manager.wallpaperInfo == null) { "Live system wallpaper cannot be preserved by this static fixture" }
            if (Build.VERSION.SDK_INT >= 34)
                check(manager.getWallpaperInfo(WallpaperManager.FLAG_LOCK) == null) { "Live lock wallpaper cannot be preserved by this static fixture" }
            val systemId = manager.getWallpaperId(WallpaperManager.FLAG_SYSTEM)
            val lockId = manager.getWallpaperId(WallpaperManager.FLAG_LOCK)
            check(systemId > 0) { "No readable configured static system wallpaper; fixture will not substitute a default" }
            val system = requireNotNull(readWallpaper(WallpaperManager.FLAG_SYSTEM)) { "Original system wallpaper is not readable" }
            val capturedSystemPixels = imagePixels(system)
            val lock = readWallpaper(WallpaperManager.FLAG_LOCK)
            check((lockId > 0) == (lock != null)) { "Original lock wallpaper state cannot be captured reliably" }
            val capturedLockPixels = lock?.let(::imagePixels)
            check(directory.mkdirs() || directory.isDirectory)
            File(directory, "original-system.img").writeBytes(system)
            lock?.let { File(directory, "original-lock.img").writeBytes(it) }
            originalSystem = system
            originalLock = lock
            systemPixels = capturedSystemPixels
            lockPixels = capturedLockPixels
            evidence.put("backup_complete", true).put("original_system_sha256", sha256(system))
                .put("original_lock_present", lock != null)
                .put("original_lock_sha256", lock?.let(::sha256) ?: JSONObject.NULL)
                .put("original_system_pixels_sha256", capturedSystemPixels)
                .put("original_lock_pixels_sha256", capturedLockPixels ?: JSONObject.NULL)
                .put("backup_directory", directory.name)
            saveRecoveryEvidence()

            val metrics = context.resources.displayMetrics
            check(metrics.widthPixels in 1..4096 && metrics.heightPixels in 1..4096) { "Synthetic wallpaper dimensions exceed fixture bounds" }
            val color = if (systemDark) Color.WHITE else Color.BLACK
            val bitmap = Bitmap.createBitmap(metrics.widthPixels, metrics.heightPixels, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(color)
            mutationAttempted = true // A partially successful platform call still needs restoration.
            val assigned = try { manager.setBitmap(bitmap, null, false, WallpaperManager.FLAG_SYSTEM) }
            finally { bitmap.recycle() }
            check(assigned > 0) { "Platform did not assign the synthetic wallpaper" }
            await("Synthetic wallpaper ID/colors did not become effective") {
                val primary = manager.getWallpaperColors(WallpaperManager.FLAG_SYSTEM)?.primaryColor?.toArgb()
                manager.getWallpaperId(WallpaperManager.FLAG_SYSTEM) == assigned && primary != null &&
                    (if (systemDark) ColorUtils.calculateLuminance(primary) >= 0.98 else ColorUtils.calculateLuminance(primary) <= 0.02)
            }
            evidence.put("changed", true).put("synthetic_color", if (systemDark) "#FFFFFFFF" else "#FF000000")
                .put("synthetic_wallpaper_id", assigned).put("actual_colors_verified", true)
            saveRecoveryEvidence()
        } catch (failure: Throwable) {
            evidence.put("provision_error", failure.javaClass.simpleName)
            saveRecoveryEvidence()
            throw failure
        }
    }

    fun restore() {
        if (!mutationAttempted) {
            evidence.put("restored", true).put("restoration", "No wallpaper mutation attempted")
            saveRecoveryEvidence()
            return
        }
        withWallpaperPermissions {
            try {
                val system = requireNotNull(originalSystem)
                check(manager.setStream(system.inputStream(), null, true, WallpaperManager.FLAG_SYSTEM) > 0)
                val lock = originalLock
                if (lock == null) manager.clear(WallpaperManager.FLAG_LOCK)
                else check(manager.setStream(lock.inputStream(), null, true, WallpaperManager.FLAG_LOCK) > 0)
                await("Original wallpaper pixels/lock relationship were not restored") {
                    val actualSystem = readWallpaper(WallpaperManager.FLAG_SYSTEM)
                    val actualLock = readWallpaper(WallpaperManager.FLAG_LOCK)
                    actualSystem?.let(::imagePixels) == systemPixels &&
                        if (lock == null) actualLock == null && manager.getWallpaperId(WallpaperManager.FLAG_LOCK) < 0
                        else actualLock?.let(::imagePixels) == lockPixels
                }
                evidence.put("restored", true).put("restoration", "Exact decoded static image pixels and original lock sharing restored")
                    .put("restored_pixels_verified", true)
                    .put("wallpaper_ids_preserved", false)
            } catch (failure: Throwable) {
                evidence.put("restore_error", failure.javaClass.simpleName)
                throw failure
            } finally { saveRecoveryEvidence() }
        }
    }

    private fun readWallpaper(which: Int): ByteArray? {
        val descriptor = manager.getWallpaperFile(which) ?: return null
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                check(output.size() + count <= 32 * 1024 * 1024) { "Wallpaper backup exceeds fixture size bound" }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }

    private fun imagePixels(bytes: ByteArray): String {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        check(options.outWidth > 0 && options.outHeight > 0 && options.outWidth.toLong() * options.outHeight <= 16_777_216L) {
            "Wallpaper backup is not a bounded static image"
        }
        val decoded = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) { "Wallpaper backup cannot be decoded" }
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(ByteBuffer.allocate(8).putInt(decoded.width).putInt(decoded.height).array())
            val pixels = IntArray(decoded.width)
            val row = ByteBuffer.allocate(decoded.width * 4)
            for (y in 0 until decoded.height) {
                decoded.getPixels(pixels, 0, decoded.width, 0, y, decoded.width, 1)
                row.clear(); pixels.forEach { row.putInt(it) }; digest.update(row.array())
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        } finally { decoded.recycle() }
    }

    private inline fun <T> withWallpaperPermissions(block: () -> T): T {
        automation.adoptShellPermissionIdentity(Manifest.permission.SET_WALLPAPER,
            "android.permission.READ_WALLPAPER_INTERNAL", Manifest.permission.QUERY_ALL_PACKAGES)
        try { return block() } finally { automation.dropShellPermissionIdentity() }
    }

    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        do {
            if (condition()) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        error(message)
    }

    private fun saveRecoveryEvidence() {
        check(directory.mkdirs() || directory.isDirectory)
        File(directory, "wallpaper-state.json").writeText(evidence.toString(2))
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}
