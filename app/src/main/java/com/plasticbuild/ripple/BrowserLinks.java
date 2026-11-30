package com.plasticbuild.ripple;

import android.content.Context;

/** Destination mode is independent of the live search engine documents. */
public final class BrowserLinks {
    private static final String KEY="default_browser_links";
    private BrowserLinks() {}
    public static boolean useDefault(Context context) {
        return context.getSharedPreferences("circle_custom",Context.MODE_PRIVATE).getBoolean(KEY,false);
    }
    public static void setUseDefault(Context context,boolean enabled) {
        context.getSharedPreferences("circle_custom",Context.MODE_PRIVATE).edit().putBoolean(KEY,enabled).apply();
    }
}
