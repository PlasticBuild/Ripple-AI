package com.plasticbuild.ripple

import android.content.Context
import com.plasticbuild.ripple.data.OverlayConfigCodec
import org.json.JSONObject
import java.io.FileNotFoundException

/** Bundled, reviewed defaults fill missing keys; existing user choices are never replaced. */
internal object PublicReleaseDefaults {
    const val ASSET = "public-defaults.json"
    data class Result(val applied: Int, val preserved: Int, val status: String)

    /** Read only when creating a new memory document. Existing document policy is authoritative. */
    fun unifiedMemoryDefault(context: Context): Boolean =
        WorkspaceStore.base(context).getSharedPreferences("circle_custom", 0).all["public_default_user_memory_unified"] as? Boolean ?: true

    @Synchronized fun seedUnset(context: Context): Result {
        val text = try {
            context.assets.open(ASSET).use { stream ->
                val bytes = stream.readBytesBounded()
                String(bytes, Charsets.UTF_8)
            }
        } catch (_: FileNotFoundException) { return Result(0, 0, "NO_PROFILE") }
        catch (_: Exception) { return Result(0, 0, "REJECTED") }
        return apply(context, text)
    }

    private fun java.io.InputStream.readBytesBounded(): ByteArray {
        val buffer = java.io.ByteArrayOutputStream()
        val scratch = ByteArray(16 * 1024)
        while (true) {
            val count = read(scratch)
            if (count < 0) break
            require(buffer.size() + count <= ReusableSettingsProfile.MAX_BYTES)
            buffer.write(scratch, 0, count)
        }
        return buffer.toByteArray()
    }

    internal fun apply(context: Context, text: String,
        specs: List<ReusableSettingsProfile.Spec> = ReusableSettingsRegistry.specs): Result {
        if (text.toByteArray(Charsets.UTF_8).size > ReusableSettingsProfile.MAX_BYTES) return Result(0, 0, "REJECTED")
        val base = WorkspaceStore.base(context)
        val valuesForDevice = try {
            val values = ReusableSettingsProfile.decodePublic(JSONObject(text), specs).second
            adaptUnsetOverlay(base, values)
        }
            catch (_: Exception) { return Result(0, 0, "REJECTED") }
        var applied = 0
        var preserved = 0
        for ((store, values) in valuesForDevice.groupBy { it.spec.address.store }) {
            val prefs = base.getSharedPreferences(store, Context.MODE_PRIVATE)
            val edit = prefs.edit()
            var pending = 0
            for ((spec, value) in values) {
                val key = spec.address.key
                if (prefs.contains(key)) { preserved++; continue }
                when (value) {
                    is Boolean -> edit.putBoolean(key, value)
                    is Int -> edit.putInt(key, value)
                    is Long -> edit.putLong(key, value)
                    is Float -> edit.putFloat(key, value)
                    is String -> edit.putString(key, value)
                    is Set<*> -> { @Suppress("UNCHECKED_CAST") edit.putStringSet(key, value as Set<String>) }
                    else -> return Result(applied, preserved, "REJECTED")
                }
                pending++
            }
            if (pending > 0 && !edit.commit()) return Result(applied, preserved, "STORAGE_FAILED")
            applied += pending
        }
        return Result(applied, preserved, "APPLIED")
    }

    /** Choose one screen's defaults per orientation only when creating a nonfoldable's config. */
    private fun adaptUnsetOverlay(context: Context, values: List<ReusableSettingsProfile.Value>): List<ReusableSettingsProfile.Value> {
        val address = ReusableSettingsProfile.Address("overlay_prefs", "overlay_config")
        val overlay = values.singleOrNull { it.spec.address == address } ?: return values
        if (context.getSharedPreferences(address.store, Context.MODE_PRIVATE).contains(address.key) ||
            FoldableDevice.supportsDisplayTargeting(context)) return values
        val config = OverlayConfigCodec.decode(overlay.value as String)
        if (config.segments.none { it.targetScreen != 0 }) return values
        // Prefer cover-screen rules for ordinary phones. Fall back independently per
        // orientation, retaining every configured segment for the selected screen.
        val screenForOrientation = (1..2).associateWith { orientation ->
            (1..2).firstOrNull { screen -> config.segments.any {
                it.targetScreen == screen && (it.targetOrientation == 0 || it.targetOrientation == orientation)
            } }
        }
        val segments = config.segments.mapNotNull { segment ->
            if (segment.targetScreen == 0) segment else {
                val orientations = (1..2).filter { orientation ->
                    screenForOrientation[orientation] == segment.targetScreen &&
                        (segment.targetOrientation == 0 || segment.targetOrientation == orientation)
                }
                when (orientations.size) {
                    0 -> null
                    1 -> segment.copy(targetScreen = 0, targetOrientation = orientations.single())
                    else -> segment.copy(targetScreen = 0)
                }
            }
        }
        val adapted = ReusableSettingsProfile.Value(overlay.spec, OverlayConfigCodec.encode(config.copy(segments = segments)))
        return values.map { if (it.spec.address == address) adapted else it }
    }
}
