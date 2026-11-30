package com.plasticbuild.ripple;

import android.content.Context;

/** Auto reuses Balanced and conservatively adds the bundled English/Turkish Quality pass. */
public final class OcrProfiles {
    public static final String KEY = "ocr_performance_profile";
    public static final String AUTO = "auto", BALANCED = "balanced", QUALITY = "quality";
    /** Decode-only compatibility for already frozen PDF jobs. */
    public static final String FAST = "fast";
    private OcrProfiles() {}
    static String screenProfile(String stored) {
        return BALANCED.equals(stored) || QUALITY.equals(stored) ? stored : AUTO;
    }
    static boolean isRecognized(String value) {
        return AUTO.equals(value) || FAST.equals(value) || BALANCED.equals(value) || QUALITY.equals(value);
    }
    public static String selected(Context context) {
        android.content.SharedPreferences prefs = context.getSharedPreferences("circle_custom", 0);
        String value;
        try { value = prefs.getString(KEY, AUTO); }
        catch (ClassCastException invalidStoredType) { value = null; }
        String selected = screenProfile(value);
        if (FAST.equals(value)) prefs.edit().putString(KEY, AUTO).apply();
        return selected;
    }
    public static void select(Context context, String value) {
        if (!isRecognized(value)) throw new IllegalArgumentException("Unknown OCR profile");
        context.getSharedPreferences("circle_custom", 0).edit().putString(KEY, screenProfile(value)).apply();
    }
}
