package com.plasticbuild.ripple

import android.content.Context

internal object ObjectDetectionSettings {
    const val KEY = "local_object_detection"
    const val PROFILE_KEY = "local_object_detection_profile"
    enum class Profile(val id: String, val title: String, val asset: String, val inputSize: Int) {
        FAST("fast", "Fast", "object-detection/efficientdet-lite0-int8.tflite", 320),
        BALANCED("balanced", "Balanced", "object-detection/efficientdet-lite1-int8.tflite", 384),
        QUALITY("quality", "Quality", "object-detection/efficientdet-lite2-int8.tflite", 448)
    }
    fun profile(context: Context): Profile {
        val id = context.getSharedPreferences("circle_custom", 0).getString(PROFILE_KEY, "fast")
        return Profile.entries.firstOrNull { it.id == id } ?: Profile.FAST
    }
    fun setProfile(context: Context, profile: Profile) {
        context.getSharedPreferences("circle_custom", 0).edit().putString(PROFILE_KEY, profile.id).apply()
    }
    fun enabled(context: Context) = context.getSharedPreferences("circle_custom", 0).getBoolean(KEY, true)
    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("circle_custom", 0).edit().putBoolean(KEY, enabled).apply()
    }
}
