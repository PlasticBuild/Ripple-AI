package com.plasticbuild.ripple;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** First setup progress stays in settings; normal translation remains local. */
public final class OfflinePackSettings extends LinearLayout implements SharedPreferences.OnSharedPreferenceChangeListener {
    private final TextView title, state, explanation;
    private final Button retry;
    private final Button packsToggle;
    private final LanguagePackView packs;
    private boolean expanded;
    private final SharedPreferences preferences;
    private boolean attached;
    private final Runnable refresh = this::refreshState;

    private boolean inventoryChanged;
    private void refreshState(){
        bind();
        if(expanded && inventoryChanged)packs.refresh();
        inventoryChanged=false;
    }

    public OfflinePackSettings(Context context) { this(context, true); }

    /** Both Settings and Search are passive. Keep the legacy two-argument constructor. */
    public OfflinePackSettings(Context context, boolean startOnAttach) {
        super(context);
        setOrientation(VERTICAL);
        setPadding(dp(12), dp(12), dp(12), dp(12));
        preferences = OfflinePacks.preferences(context);
        title = label("Offline language packs", 16);
        state = label("", 14);
        state.setPadding(0, dp(8), 0, dp(4));
        explanation = label("", 12);
        retry = new Button(context);
        retry.setText("Download all on Wi-Fi");
        retry.setAllCaps(false);
        retry.setOnClickListener(view -> {
            if (OfflinePacks.failed(getContext())) OfflinePacks.retry(getContext());
            else OfflinePacks.start(getContext());
        });
        addView(title, new LayoutParams(-1, -2));
        addView(state, new LayoutParams(-1, -2));
        addView(explanation, new LayoutParams(-1, -2));
        LayoutParams button = new LayoutParams(-1, dp(48));
        button.topMargin = dp(8);
        addView(retry, button);
        packsToggle=new Button(context);packsToggle.setAllCaps(false);
        packs=new LanguagePackView(context);
        packsToggle.setOnClickListener(view->{expanded=!expanded;packs.expand(expanded);bind();});
        LayoutParams toggleSize=new LayoutParams(-1,dp(48));toggleSize.topMargin=dp(8);
        addView(packsToggle,toggleSize);addView(packs,new LayoutParams(-1,-2));
        bind();
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private TextView label(String text, int size) {
        TextView view = new TextView(getContext());
        view.setText(text);
        view.setTextSize(size);
        return view;
    }

    public void bind() {
        int color = ThemeSupport.text(getContext());
        title.setTextColor(color); state.setTextColor(color); explanation.setTextColor(color); retry.setTextColor(color);
        setBackground(ThemeSupport.glassDrawable(getContext()));
        retry.setBackground(ThemeSupport.glassDrawable(getContext()));
        packsToggle.setTextColor(color);packsToggle.setBackground(ThemeSupport.glassDrawable(getContext()));
        packsToggle.setText(expanded?"Language packs ▴":"Language packs ▾");packsToggle.setContentDescription(expanded?"Collapse language packs":"Expand language packs");
        packs.bindTheme();
        String status = OfflinePacks.status(getContext());
        if (!status.contentEquals(state.getText())) state.setText(status);
        boolean ready = OfflinePacks.ready(getContext());
        String detail = ready ? "Installed languages work on this device without an internet connection."
            : "Choose a language below or translate now to download just what you need. The full library (about 2 GB) downloads automatically while charging on unmetered Wi-Fi.";
        if (!detail.contentEquals(explanation.getText())) explanation.setText(detail);
        retry.setText(OfflinePacks.failed(getContext()) ? "Retry setup" : "Download all on Wi-Fi");
        retry.setVisibility(!ready && (!OfflinePacks.preparing() || OfflinePacks.failed(getContext())) ? View.VISIBLE : View.GONE);
        retry.setEnabled(!LanguagePacks.busy());
    }

    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        preferences.registerOnSharedPreferenceChangeListener(this);
        bind();
    }

    protected void onDetachedFromWindow() {
        attached = false;
        preferences.unregisterOnSharedPreferenceChangeListener(this);
        removeCallbacks(refresh);
        inventoryChanged=false;
        super.onDetachedFromWindow();
    }

    public void onSharedPreferenceChanged(SharedPreferences changed, String key) {
        if (!attached) return;
        // Progress counters only change the header. Requery once on a state transition or explicit action.
        if(key==null || LanguagePacks.REVISION.equals(key) || "complete".equals(key) || "state".equals(key))inventoryChanged=true;
        removeCallbacks(refresh);
        post(refresh);
    }

    protected void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        bind();
    }
}
