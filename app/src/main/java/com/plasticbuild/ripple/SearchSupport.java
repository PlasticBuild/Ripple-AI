package com.plasticbuild.ripple;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.view.Gravity;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.LifecycleEventObserver;
import com.plasticbuild.ripple.data.BitmapRepository;
import java.util.function.BooleanSupplier;
import android.widget.TextView;
import android.widget.Toast;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/** Text search destinations share the enabled engine list with reverse image search. */
public final class SearchSupport {
    private SearchSupport() {}
    public static String textUrl(String engine,String text) {
        engine=EngineSupport.displayName(engine);
        if(text==null || text.trim().isEmpty())return null;
        if(CustomBrowserEngines.isId(engine))return CustomBrowserEngines.searchUrl(engine,text);
        String base;
        if("Google".equals(engine))base="https://www.google.com/search?q=";
        else if(AskBraveBrowser.NAME.equals(engine))return AskBraveBrowser.textUrl(text);
        else return null; // Native assistants use their owned composer handoff.
        try{return base+URLEncoder.encode(text,"UTF-8");}
        catch(java.io.UnsupportedEncodingException impossible){throw new AssertionError(impossible);}
    }
    public static List<String> destinations(Context context) {
        List<String> order=EngineSupport.orderedNames(context);
        List<String> result=new ArrayList<String>();
        for(String name:order)if(EngineSupport.enabled(context,name))result.add(name);
        return result;
    }
    public static void open(Context context,String text) {
        open(context,text,null);
    }
    public static void open(Context context,String text,Runnable beforeNavigate) {
        open(context,text,null,beforeNavigate);
    }
    public static void open(Context context,String text,String quietContext,Runnable beforeNavigate) {
        open(context,text,quietContext,beforeNavigate,()->true);
    }

    private static boolean ghostSelection(Context context, SearchBridge.Target owner) {
        if(context instanceof TranslateActivity && ((TranslateActivity)context).getIntent()
                .getBooleanExtra(TextSearchResultsActivity.GHOST,false))return true;
        BitmapRepository captures=BitmapRepository.INSTANCE;
        Boolean ghost=captures.captureGhost(captures.getScreenshot());
        return Boolean.TRUE.equals(ghost) || (owner!=null && owner.ghostSelection()) ||
            (ghost==null && owner==null && GhostPreferences.INSTANCE.keepOn(context));
    }

    private static boolean usable(Context context) {
        if(context instanceof android.app.Activity) {
            android.app.Activity activity=(android.app.Activity)context;
            if(activity.isFinishing() || activity.isDestroyed())return false;
        }
        if(context instanceof LifecycleOwner && !((LifecycleOwner)context).getLifecycle()
                .getCurrentState().isAtLeast(Lifecycle.State.RESUMED))return false;
        return ScreenSessionDismissal.captureAllowed(context);
    }

    public static void open(Context context,String text,String quietContext,Runnable beforeNavigate,BooleanSupplier stillCurrent) {
        if(context==null || text==null || text.trim().isEmpty() || !usable(context) || !stillCurrent.getAsBoolean())return;
        if(!SelectedTextSearch.valid(text)){Toast.makeText(context,"Select a shorter passage to search (up to 16,000 characters).",Toast.LENGTH_LONG).show();return;}
        final SearchBridge.Target owner=SearchBridge.current();
        final ScreenProcessing processor=ScreenProcessing.current();
        final long revision=BitmapRepository.INSTANCE.getTextOwnerRevision();
        final boolean ghost=ghostSelection(context,owner);
        final boolean localOnly=ChatRoutingSettings.INSTANCE.localOnly(context);
        final List<String> engines=destinations(context);
        if(ghost)engines.removeIf(engine->!TextSearchResultsActivity.ghostEngine(engine));
        if(engines.isEmpty()){
            Toast.makeText(context,ghost?"Enable Local AI or Lumo to search privately.":"Enable Local AI, Lumo, Google AI, Duck.ai or Brave AI to search text.",Toast.LENGTH_LONG).show();
            return;
        }
        Dialog dialog=new Dialog(context,ThemeSupport.dialogTheme(context)){
            private ScreenSessionDismissal guard;
            private final LifecycleEventObserver observer=(source,event)->{
                if(event==Lifecycle.Event.ON_STOP || event==Lifecycle.Event.ON_DESTROY)dismiss();
            };
            @Override protected void onStart(){
                super.onStart();
                guard=new ScreenSessionDismissal(context,this::dismiss,false);
                if(context instanceof LifecycleOwner)((LifecycleOwner)context).getLifecycle().addObserver(observer);
            }
            @Override protected void onStop(){
                if(context instanceof LifecycleOwner)((LifecycleOwner)context).getLifecycle().removeObserver(observer);
                if(guard!=null){guard.close();guard=null;}
                super.onStop();
            }
        };
        LinearLayout panel=new LinearLayout(context);panel.setOrientation(LinearLayout.VERTICAL);
        int pad=dp(context,16), touch=dp(context,48);
        panel.setPadding(pad,pad,pad,pad);panel.setBackground(ThemeSupport.glassDrawable(context));
        LinearLayout header=new LinearLayout(context);header.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading=new TextView(context);heading.setText("Search with");heading.setTextSize(18);
        heading.setAccessibilityHeading(true);heading.setTextColor(ThemeSupport.text(context));
        header.addView(heading,new LinearLayout.LayoutParams(0,-2,1f));
        header.addView(new CloseButton(context,dialog::dismiss),new LinearLayout.LayoutParams(touch,touch));
        panel.addView(header,new LinearLayout.LayoutParams(-1,-2));
        ScrollView viewport=new ScrollView(context);
        LinearLayout choices=new LinearLayout(context);choices.setOrientation(LinearLayout.VERTICAL);
        viewport.addView(choices,new ScrollView.LayoutParams(-1,-2));
        panel.addView(viewport,new LinearLayout.LayoutParams(-1,-2,1f));
        for(String engine:engines){
            Button button=new Button(context);button.setAllCaps(false);button.setText(destinationLabel(context,engine));
            button.setTextColor(ThemeSupport.text(context));button.setBackground(ThemeSupport.glassDrawable(context));
            button.setMinHeight(touch);button.setMinimumHeight(touch);button.setSingleLine(false);
            button.setPadding(pad,pad/2,pad,pad/2);
            LinearLayout.LayoutParams layout=new LinearLayout.LayoutParams(-1,-2);layout.topMargin=dp(context,8);choices.addView(button,layout);
            button.setOnClickListener(view->{
                // An old button must not forward text to a new capture or silently
                // turn an earlier Prepare choice into a Send after settings change.
                if(!dialog.isShowing() || !view.isAttachedToWindow())return;
                boolean current=usable(context) && processor==ScreenProcessing.current() &&
                    revision==BitmapRepository.INSTANCE.getTextOwnerRevision() && owner==SearchBridge.current() &&
                    ghost==ghostSelection(context,owner) && localOnly==ChatRoutingSettings.INSTANCE.localOnly(context) &&
                    stillCurrent.getAsBoolean() && destinations(context).contains(engine);
                dialog.dismiss();
                if(!current)return;
                if(beforeNavigate!=null)beforeNavigate.run();
                // Closing a parent panel can synchronously replace the active route.
                // Never deliver the previous selection to a newly registered chat.
                if(!ScreenSessionDismissal.captureAllowed(context) || owner!=SearchBridge.current() ||
                    revision!=BitmapRepository.INSTANCE.getTextOwnerRevision() ||
                    ghost!=ghostSelection(context,owner) || localOnly!=ChatRoutingSettings.INSTANCE.localOnly(context))return;
                if(ghost){
                    // When Translate covers the original chat, its bridge is paused.
                    // The replacement results owner must inherit transient Ghost mode.
                    if(owner!=null && owner.ghostSelection()){
                        owner.openText(text,engine,null);
                    }else TextSearchResultsActivity.openGhost(context,text,engine);
                }else route(context,engine,text,quietContext);
            });
        }
        NativeAppFontBinding fonts=NativeAppFontBinding.bind(panel);
        dialog.setOnDismissListener(ignored->fonts.close());
        dialog.setContentView(panel);Window window=dialog.getWindow();
        if(window!=null){if(!(context instanceof android.app.Activity))window.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);window.setBackgroundDrawableResource(android.R.color.transparent);WindowBackdropBlur.install(window);window.setGravity(Gravity.CENTER);}
        dialog.show();if(window!=null)window.setLayout(Math.min(dp(context,340),context.getResources().getDisplayMetrics().widthPixels-dp(context,32)),-2);
    }
    public static void route(Context context,String engine,String text) {
        route(context,engine,text,null);
    }
    public static void route(Context context,String engine,String text,String quietContext) {
        engine=EngineSupport.displayName(engine);
        if(context==null||!SelectedTextSearch.valid(text)||!destinations(context).contains(engine))return;
        SearchBridge.openText(context,text,engine,quietContext);
    }
    public static String prepareTextRoute(Context context,String engine,String text,String quietContext) {
        engine=EngineSupport.displayName(engine);
        if(context==null||!SelectedTextSearch.valid(text)||!destinations(context).contains(engine))return null;
        if("Lumo".equals(engine)){LumoSupport.prepareText(context,text,ChatRoutingSettings.INSTANCE.localOnly(context),quietContext);return LumoSupport.currentUrl();}
        if("Local AI".equals(engine))return LumoSupport.prepareLocalText(context,text,quietContext);
        if(AskBraveBrowser.NAME.equals(engine))return LumoSupport.prepareBraveText(context,text,ChatRoutingSettings.INSTANCE.localOnly(context),quietContext);
        if("Duck.ai".equals(engine))return LumoSupport.prepareDuckText(context,text,ChatRoutingSettings.INSTANCE.localOnly(context),quietContext);
        if(CaptureProviderRoutes.isCustomId(engine))return LumoSupport.prepareProviderText(context,engine,text,quietContext);
        return textUrl(engine,text);
    }
    /** Lens preference also supports native word searches; images never enter this intent. */
    public static boolean nativeGoogleText(Context context,String text) {
        if(context==null||!SelectedTextSearch.valid(text)||!new com.plasticbuild.ripple.utils.UIPreferences(context).isUseGoogleLensOnly())return false;
        Intent intent=new Intent(Intent.ACTION_WEB_SEARCH).setPackage("com.google.android.googlequicksearchbox")
            .putExtra(android.app.SearchManager.QUERY,text);
        if(!(context instanceof android.app.Activity))intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if(context.getPackageManager().resolveActivity(intent,PackageManager.MATCH_DEFAULT_ONLY)==null)return false;
        try{context.startActivity(intent);return true;}
        catch(android.content.ActivityNotFoundException|SecurityException unavailable){return false;}
    }
    static String destinationLabel(Context context,String engine) {
        engine=EngineSupport.displayName(engine);
        String label=EngineSupport.label(engine);
        if(!ChatRoutingSettings.INSTANCE.localOnly(context)||"Local AI".equals(engine))return label;
        return CaptureProviderRoutes.nativeProvider(engine)!=null?"Prepare for "+label:"Send to "+label;
    }
    public static void browser(Context context,String url) {
        launchBrowser(context,url,false,0);
    }
    /** Browser-owned Custom Tab: it uses the default browser's settings, not WebView. */
    public static void resultBrowser(Context context,String url) {
        resultBrowser(context,url,0);
    }
    public static void resultBrowser(Context context,String url,int panelHeightPx) {
        Uri uri=Uri.parse(url);
        if(!"https".equalsIgnoreCase(uri.getScheme())&&!"http".equalsIgnoreCase(uri.getScheme()))return;
        if(!BrowserLinks.useDefault(context)&&SearchBridge.openResult(url))return;
        launchBrowser(context,url,true,panelHeightPx);
    }
    /** Chat links always retain their actual owner's isolated browser profile. */
    public static void chatResultBrowser(Context context,String url,int panelHeightPx,String chatSessionId) {
        if(context==null||url==null)return;
        Uri uri=Uri.parse(url);
        if((!"https".equalsIgnoreCase(uri.getScheme())&&!"http".equalsIgnoreCase(uri.getScheme()))||uri.getHost()==null)return;
        if(chatSessionId==null||!BrowserPrivacy.INSTANCE.isSessionActive(chatSessionId)){
            Toast.makeText(context,"This chat has ended. Open a link from your current chat.",Toast.LENGTH_SHORT).show();return;
        }
        if(SearchBridge.openChatResult(url,chatSessionId))return;
        Intent intent=new Intent(context,com.plasticbuild.ripple.WebViewActivity.class)
            .putExtra("url",url).putExtra("chat_session_id",chatSessionId);
        if(!(context instanceof android.app.Activity))intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }
    private static void launchBrowser(Context context,String url,boolean panel,int panelHeightPx) {
        Uri uri=Uri.parse(url);
        if(!"https".equalsIgnoreCase(uri.getScheme())&&!"http".equalsIgnoreCase(uri.getScheme()))return;
        Intent intent=new Intent(Intent.ACTION_VIEW,uri).addCategory(Intent.CATEGORY_BROWSABLE);
        if(!panel||!(context instanceof android.app.Activity))intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        // Resolve a neutral URL first so Google app links cannot override the chosen browser.
        Intent probe=new Intent(Intent.ACTION_VIEW,Uri.parse("https://example.invalid/")).addCategory(Intent.CATEGORY_BROWSABLE);
        ResolveInfo browser=context.getPackageManager().resolveActivity(probe,PackageManager.MATCH_DEFAULT_ONLY);
        if(browser!=null&&browser.activityInfo!=null&&!"android".equals(browser.activityInfo.packageName)){
            // A resolver/chooser is not itself a registered HTTPS handler.
            for(ResolveInfo candidate:context.getPackageManager().queryIntentActivities(probe,PackageManager.MATCH_DEFAULT_ONLY)){
                if(candidate.activityInfo!=null&&browser.activityInfo.packageName.equals(candidate.activityInfo.packageName)&&
                        browser.activityInfo.name.equals(candidate.activityInfo.name)){
                    intent.setPackage(browser.activityInfo.packageName);break;
                }
            }
        }
        if(panel){
            // Public Custom Tabs intent protocol, without a persistent browser service.
            android.os.Bundle extras=new android.os.Bundle();
            extras.putBinder("android.support.customtabs.extra.SESSION",null);
            extras.putBoolean("android.support.customtabs.extra.ENABLE_URLBAR_HIDING",true);
            extras.putInt("android.support.customtabs.extra.TITLE_VISIBILITY",0);
            int chromeColor=ThemeSupport.copyGlass(context)|0xff000000;
            extras.putInt("android.support.customtabs.extra.TOOLBAR_COLOR",chromeColor);
            extras.putInt("android.support.customtabs.extra.SECONDARY_TOOLBAR_COLOR",chromeColor);
            extras.putInt("androidx.browser.customtabs.extra.NAVIGATION_BAR_COLOR",chromeColor);
            extras.putInt("androidx.browser.customtabs.extra.NAVIGATION_BAR_DIVIDER_COLOR",chromeColor);
            extras.putInt("androidx.browser.customtabs.extra.COLOR_SCHEME",ThemeSupport.isDark(context)?2:1);
            extras.putInt("androidx.browser.customtabs.extra.SHARE_STATE",1);
            extras.putBoolean("android.support.customtabs.extra.SHARE_MENU_ITEM",true);
            // A browser-owned sheet can request the measured height, but cannot be
            // embedded or placed at an arbitrary centered rectangle like our Compose sheet.
            int windowHeight=context.getResources().getDisplayMetrics().heightPixels;
            if(android.os.Build.VERSION.SDK_INT>=30&&context instanceof android.app.Activity)
                windowHeight=((android.app.Activity)context).getWindowManager().getCurrentWindowMetrics().getBounds().height();
            int height=panelHeightPx>0?panelHeightPx:Math.round(windowHeight*.90f);
            extras.putInt("androidx.browser.customtabs.extra.INITIAL_ACTIVITY_HEIGHT_PX",Math.max(1,Math.min(height,windowHeight)));
            extras.putInt("androidx.browser.customtabs.extra.ACTIVITY_HEIGHT_RESIZE_BEHAVIOR",2);
            extras.putInt("androidx.browser.customtabs.extra.TOOLBAR_CORNER_RADIUS_DP",28);
            extras.putParcelable("android.support.customtabs.extra.CLOSE_BUTTON_ICON",browserBackIcon(context));
            intent.putExtras(extras);
        }
        try{context.startActivity(intent);}
        catch(android.content.ActivityNotFoundException error){
            if(intent.getPackage()!=null){
                try{context.startActivity(intent.setPackage(null));return;}
                catch(android.content.ActivityNotFoundException unavailable){/* No remaining handler. */}
            }
            Toast.makeText(context,"No browser is available for this search.",Toast.LENGTH_SHORT).show();
        }
    }
    private static android.graphics.Bitmap browserBackIcon(Context context){
        int size=dp(context,24);
        android.graphics.Bitmap icon=android.graphics.Bitmap.createBitmap(size,size,android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas canvas=new android.graphics.Canvas(icon);canvas.scale(size/24f,size/24f);
        android.graphics.Paint paint=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        paint.setColor(ThemeSupport.text(context));paint.setStrokeWidth(2);paint.setStyle(android.graphics.Paint.Style.STROKE);
        paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);paint.setStrokeJoin(android.graphics.Paint.Join.ROUND);
        android.graphics.Path arrow=new android.graphics.Path();arrow.moveTo(12,5);arrow.lineTo(5,12);arrow.lineTo(12,19);arrow.moveTo(5,12);arrow.lineTo(20,12);canvas.drawPath(arrow,paint);
        return icon;
    }
    public static void share(Context context,String url,String title) {
        if(url==null)return;
        Uri uri=Uri.parse(url);
        if(!"https".equalsIgnoreCase(uri.getScheme())&&!"http".equalsIgnoreCase(uri.getScheme()))return;
        Intent send=new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,url);
        if(title!=null&&!title.trim().isEmpty())send.putExtra(Intent.EXTRA_TITLE,title);
        try{context.startActivity(Intent.createChooser(send,"Share page").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));}
        catch(android.content.ActivityNotFoundException error){Toast.makeText(context,"No sharing app is available.",Toast.LENGTH_SHORT).show();}
    }
    private static int dp(Context c,int value){return Math.round(value*c.getResources().getDisplayMetrics().density);}
}
