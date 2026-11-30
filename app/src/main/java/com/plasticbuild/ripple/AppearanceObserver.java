package com.plasticbuild.ripple;

import android.content.ComponentCallbacks;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.view.View;

/** Event-driven repaint ownership for native controls. Never rebuilds capture, OCR or selection state. */
public final class AppearanceObserver implements View.OnAttachStateChangeListener, ComponentCallbacks, AutoCloseable {
    private final View view;
    private final Runnable repaint;
    private final Runnable refresh;
    private final SharedPreferences.OnSharedPreferenceChangeListener preference;
    private SharedPreferences preferences;
    private Context application;
    private boolean observing, released;

    private AppearanceObserver(View view, Runnable repaint) {
        this.view=view;this.repaint=repaint;
        refresh=()->{if(observing&&!released)this.repaint.run();};
        preference=(prefs,key)->{if(AppearancePreferences.isAppearanceKey(key))schedule();};
    }
    public static AppearanceObserver observe(View view, Runnable repaint) {
        AppearanceObserver observer=new AppearanceObserver(view,repaint);
        view.addOnAttachStateChangeListener(observer);
        if(view.isAttachedToWindow())observer.onViewAttachedToWindow(view);
        return observer;
    }
    private void schedule() {
        if(observing&&!released){view.removeCallbacks(refresh);view.post(refresh);}
    }
    @Override public void onViewAttachedToWindow(View attached) {
        if(observing||released)return;
        preferences=view.getContext().getSharedPreferences("circle_custom",0);
        application=view.getContext().getApplicationContext();
        observing=true;
        preferences.registerOnSharedPreferenceChangeListener(preference);
        application.registerComponentCallbacks(this);
        schedule();
    }
    @Override public void onViewDetachedFromWindow(View detached) { unregister(); }
    private void unregister() {
        view.removeCallbacks(refresh);
        if(!observing)return;
        observing=false;
        preferences.unregisterOnSharedPreferenceChangeListener(preference);
        application.unregisterComponentCallbacks(this);
        preferences=null;application=null;
    }
    @Override public void onConfigurationChanged(Configuration configuration) { schedule(); }
    @Override public void onLowMemory() {}
    @Override public void close() {
        if(released)return;
        released=true;unregister();view.removeOnAttachStateChangeListener(this);
    }
}
