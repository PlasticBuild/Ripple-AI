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
    private final boolean startOnAttach;
    private final SharedPreferences preferences;
    private boolean attached;
    private final Runnable refresh = this::refreshState;

    private void refreshState(){bind();if(expanded)packs.refresh();}

    public OfflinePackSettings(Context context) { this(context, true); }

    /** Search may display these controls without authorizing setup or downloads. */
    public OfflinePackSettings(Context context, boolean startOnAttach) {
        super(context);
        this.startOnAttach = startOnAttach;
        setOrientation(VERTICAL);
        setPadding(dp(12), dp(12), dp(12), dp(12));
        preferences = OfflinePacks.preferences(context);
        title = label("Offline language packs", 16);
        state = label("", 14);
        state.setPadding(0, dp(8), 0, dp(4));
        explanation = label("", 12);
        retry = new Button(context);
        retry.setText(startOnAttach ? "Retry setup" : "Set up offline language packs");
        retry.setAllCaps(false);
        retry.setOnClickListener(view -> {
            if (startOnAttach || OfflinePacks.status(getContext()).contains("Retry")) OfflinePacks.retry(getContext());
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
            : "One-time Wi-Fi setup: about 2 GB. After setup, translation works fully offline.";
        if (!detail.contentEquals(explanation.getText())) explanation.setText(detail);
        retry.setVisibility(!ready && (!startOnAttach || status.contains("Retry")) ? View.VISIBLE : View.GONE);
        packsToggle.setVisibility(ready?View.VISIBLE:View.GONE);
        if(!ready && expanded){expanded=false;packs.expand(false);packsToggle.setText("Language packs ▾");}
    }

    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        preferences.registerOnSharedPreferenceChangeListener(this);
        if (startOnAttach) OfflinePacks.start(getContext());
        bind();
    }

    protected void onDetachedFromWindow() {
        attached = false;
        preferences.unregisterOnSharedPreferenceChangeListener(this);
        removeCallbacks(refresh);
        super.onDetachedFromWindow();
    }

    public void onSharedPreferenceChanged(SharedPreferences changed, String key) {
        if (!attached) return;
        removeCallbacks(refresh);
        post(refresh);
    }

    protected void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        bind();
    }
}
