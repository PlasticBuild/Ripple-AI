package com.plasticbuild.ripple;

import android.content.*;
import android.hardware.display.DisplayManager;
import android.os.*;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.*;
import java.util.ArrayList;
import java.util.List;

/** Rebinds only the activation windows when the phone's logical screen changes. */
public final class ActivationDisplays implements DisplayManager.DisplayListener {
    public interface Host {
        Context activationContext();
        WindowManager activationManager();
        void activationManager(WindowManager manager);
        List<View> activationViews();
        View activationBubble();
        void activationBubble(View view);
        void rebuildActivation();
        ActivationDisplays activationDisplays();
    }

    private final Host host;
    private final DisplayManager displays;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Context windowContext;
    private DisplayMetrics metrics;
    private int displayId, rotation;
    private boolean closed, force, registered;
    private static boolean rebinding;
    private final Runnable refresh = this::refresh;
    private final BroadcastReceiver screenOn = new BroadcastReceiver() {
        public void onReceive(Context c, Intent i) { schedule(false); }
    };

    public static boolean isRebinding(){return rebinding||OverlayRules.isMigrating();}
    public static ActivationDisplays connect(Host host) {
        rebinding=true;
        try{return new ActivationDisplays(host);}finally{rebinding=false;}
    }

    private ActivationDisplays(Host host) {
        this.host = host;
        Context c = host.activationContext();
        displays = (DisplayManager)c.getSystemService(Context.DISPLAY_SERVICE);
        Display display = primary();
        windowContext = c;
        metrics = readMetrics(c, display);
        OverlayRules.observe(c,metrics);
        displayId = display == null ? Display.DEFAULT_DISPLAY : display.getDisplayId();
        rotation = display == null ? 0 : display.getRotation();
        WindowManager previousManager=host.activationManager();
        for(View view:new ArrayList<>(host.activationViews()))remove(previousManager,view);
        host.activationViews().clear();
        remove(previousManager,host.activationBubble());
        host.activationBubble(null);
        bind(display);
        if (displays != null) displays.registerDisplayListener(this, main);
        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(screenOn, filter, Context.RECEIVER_NOT_EXPORTED);
        else c.registerReceiver(screenOn, filter);
        registered = true;
    }

    private Display primary() {
        Display d = displays == null ? null : displays.getDisplay(Display.DEFAULT_DISPLAY);
        if (d == null && host.activationManager() != null) d = host.activationManager().getDefaultDisplay();
        return d;
    }

    private static DisplayMetrics readMetrics(Context c, Display display) {
        DisplayMetrics m = new DisplayMetrics();
        if (display != null) display.getRealMetrics(m);
        else m.setTo(c.getResources().getDisplayMetrics());
        return m;
    }

    private void bind(Display display) {
        Context c = host.activationContext();
        try {
            if (display != null && Build.VERSION.SDK_INT >= 30) {
                Context next = c.createDisplayContext(display)
                    .createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null);
                WindowManager manager = (WindowManager)next.getSystemService(Context.WINDOW_SERVICE);
                if (manager != null) {
                    windowContext = next;
                    host.activationManager(manager);
                    return;
                }
            }
        } catch (RuntimeException e) { Log.w("CircleActivation", "Could not create display window context", e); }
        windowContext = c;
        WindowManager manager = (WindowManager)c.getSystemService(Context.WINDOW_SERVICE);
        if (manager != null) host.activationManager(manager);
    }

    public static Context overlayContext(Context c) {
        ActivationDisplays state = state(c);
        return state == null ? c : state.windowContext;
    }

    private static ActivationDisplays state(Context c) {
        return c instanceof Host ? ((Host)c).activationDisplays() : null;
    }

    static DisplayMetrics currentMetrics(Context c) {
        ActivationDisplays state = state(c);
        if (state != null) return readMetrics(c, state.primary());
        DisplayManager dm = (DisplayManager)c.getSystemService(Context.DISPLAY_SERVICE);
        return readMetrics(c, dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY));
    }

    public static boolean hideInLandscape(Context c, boolean landscapeEnabled) {
        DisplayMetrics m = currentMetrics(c);
        return !landscapeEnabled && m.widthPixels>m.heightPixels;
    }

    static void fit(WindowManager.LayoutParams p,int referenceWidth,int referenceHeight,int width,int height) {
        // Geometry uses the complete display, including its navigation area.
        // Otherwise WindowManager can inset the saved bottom position again.
        if (Build.VERSION.SDK_INT >= 30) {
            p.setFitInsetsTypes(0);
            p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        }
        if (width <= 0 || height <= 0) return;
        float sx = width/(float)Math.max(1,referenceWidth), sy = height/(float)Math.max(1,referenceHeight);
        if (p.width > 0) p.width = Math.max(1, Math.min(width,Math.round(p.width*sx)));
        if (p.height > 0) p.height = Math.max(1, Math.min(height,Math.round(p.height*sy)));
        p.x = Math.max(0,Math.min(Math.max(0,width-(p.width > 0 ? p.width : 1)),Math.round(p.x*sx)));
        p.y = Math.max(0,Math.min(Math.max(0,height-(p.height > 0 ? p.height : 1)),Math.round(p.y*sy)));
    }

    public void configurationChanged() { schedule(true); }
    public void onDisplayAdded(int id) { schedule(false); }
    public void onDisplayRemoved(int id) { schedule(false); }
    public void onDisplayChanged(int id) { if (id == Display.DEFAULT_DISPLAY || id == displayId) schedule(false); }

    private void schedule(boolean force) {
        if (closed) return;
        this.force |= force;
        main.removeCallbacks(refresh);
        main.postDelayed(refresh,120);
        // A second bounded check covers OEM transitions that finish after the first notification.
        main.postDelayed(refresh,900);
    }

    private void remove(WindowManager manager, View view) {
        if (manager == null || view == null) return;
        try { manager.removeViewImmediate(view); }
        catch (RuntimeException e) { Log.w("CircleActivation", "Activation window was already detached",e); }
    }

    private void refresh() {
        if (closed) return;
        Display display = primary();
        if (display == null || display.getState() == Display.STATE_OFF) return;
        DisplayMetrics next = readMetrics(host.activationContext(),display);
        if (next.widthPixels <= 0 || next.heightPixels <= 0) return;
        boolean changed = display.getDisplayId() != displayId || display.getRotation() != rotation
            || next.widthPixels != metrics.widthPixels || next.heightPixels != metrics.heightPixels
            || next.densityDpi != metrics.densityDpi;
        if (!changed && !force) return;
        force = false;
        WindowManager oldManager = host.activationManager();
        View bubble = host.activationBubble();
        WindowManager.LayoutParams bubblePosition=null;
        if(bubble != null && bubble.getLayoutParams() instanceof WindowManager.LayoutParams){
            bubblePosition=new WindowManager.LayoutParams();
            bubblePosition.copyFrom((WindowManager.LayoutParams)bubble.getLayoutParams());
        }
        DisplayMetrics previous = metrics;
        rebinding=true;
        try{
            for (View view : new ArrayList<>(host.activationViews())) remove(oldManager,view);
            host.activationViews().clear();
            remove(oldManager,bubble);
            host.activationBubble(null);
            metrics = next;
            displayId = display.getDisplayId();
            rotation = display.getRotation();
            bind(display);
            OverlayRules.observe(host.activationContext(),next);
        }finally{rebinding=false;}
        host.rebuildActivation();
        bubble = host.activationBubble();
        if (bubblePosition != null && bubble != null && bubble.getLayoutParams() instanceof WindowManager.LayoutParams) {
            fit(bubblePosition,previous.widthPixels,previous.heightPixels,next.widthPixels,next.heightPixels);
            WindowManager.LayoutParams p = (WindowManager.LayoutParams)bubble.getLayoutParams();
            p.x=bubblePosition.x;p.y=bubblePosition.y;
            try { host.activationManager().updateViewLayout(bubble,p); }
            catch (RuntimeException e) { Log.w("CircleActivation", "Could not restore activation bubble position",e); }
        }
    }

    public void close() {
        closed = true;
        main.removeCallbacks(refresh);
        if (displays != null) displays.unregisterDisplayListener(this);
        if (registered) { host.activationContext().unregisterReceiver(screenOn);registered=false; }
    }
}
