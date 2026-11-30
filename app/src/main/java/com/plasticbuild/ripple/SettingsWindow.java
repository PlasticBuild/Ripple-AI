package com.plasticbuild.ripple;

import android.app.Activity;
import android.content.ComponentCallbacks;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.*;
import androidx.core.graphics.ColorUtils;
import java.util.function.Consumer;

/** Wallpaper glass for the settings activity; never captures or reads wallpaper pixels. */
public final class SettingsWindow implements View.OnAttachStateChangeListener,ComponentCallbacks {
 private final Activity activity;
 private final View decor;
 private final Consumer<Boolean> blurChanged=this::update;
 private final SharedPreferences preferences;
 private final Runnable refreshTheme;
 private final SharedPreferences.OnSharedPreferenceChangeListener preferenceChanged;
 private boolean registered,released,observing,blurAvailable;
 private SettingsWindow(Activity activity){
  this.activity=activity;decor=activity.getWindow().getDecorView();preferences=activity.getSharedPreferences("circle_custom",0);
  refreshTheme=()->{if(observing&&!released)update(blurAvailable);};
  preferenceChanged=(prefs,key)->{if(AppearancePreferences.isAppearanceKey(key))scheduleRefresh();};
 }
 private void scheduleRefresh(){if(observing&&!released){decor.removeCallbacks(refreshTheme);decor.post(refreshTheme);}}
 public static SettingsWindow install(Activity activity){
  SettingsWindow glass=new SettingsWindow(activity);
  Window window=activity.getWindow();
  // The inherited platform light theme must not transform our effective palette.
  if(Build.VERSION.SDK_INT>=29)glass.decor.setForceDarkAllowed(false);
  window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER|WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
  window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN|WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS|WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
  glass.update(false);decorAttach(glass);return glass;
 }
 private static void decorAttach(SettingsWindow glass){glass.decor.addOnAttachStateChangeListener(glass);if(glass.decor.isAttachedToWindow())glass.onViewAttachedToWindow(glass.decor);}
 public void onViewAttachedToWindow(View view){
  if(released)return;
  if(!observing){preferences.registerOnSharedPreferenceChangeListener(preferenceChanged);activity.getApplicationContext().registerComponentCallbacks(this);observing=true;}
  if(Build.VERSION.SDK_INT>=31){
   try{
    if(!registered){activity.getWindowManager().addCrossWindowBlurEnabledListener(activity.getMainExecutor(),blurChanged);registered=true;}
    update(activity.getWindowManager().isCrossWindowBlurEnabled());
   }catch(RuntimeException unavailable){update(false);}
  }else update(false);
 }
 public void onViewDetachedFromWindow(View view){unregister();}
 private void unregister(){
  if(observing){observing=false;preferences.unregisterOnSharedPreferenceChangeListener(preferenceChanged);activity.getApplicationContext().unregisterComponentCallbacks(this);}
  decor.removeCallbacks(refreshTheme);
  if(Build.VERSION.SDK_INT>=31 && registered){registered=false;try{activity.getWindowManager().removeCrossWindowBlurEnabledListener(blurChanged);}catch(RuntimeException ignored){}}
 }
 public void release(){if(released)return;released=true;unregister();decor.removeOnAttachStateChangeListener(this);}
 @Override public void onConfigurationChanged(Configuration configuration){scheduleRefresh();}
 @Override public void onLowMemory(){}
 private void update(boolean available){
  if(released)return;
  blurAvailable=available;
  boolean blurred=available&&ThemeSupport.allowsBlur(activity);
  Window window=activity.getWindow();
  if(ThemeSupport.allowsBlur(activity))window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER);
  else window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER);
  GradientDrawable background=new GradientDrawable(GradientDrawable.Orientation.TL_BR,
    backgroundColors(activity,blurred));
  // Full-window, square outline: blur remains behind the settings, not its controls.
  background.setCornerRadius(0);window.setBackgroundDrawable(background);
  if(Build.VERSION.SDK_INT>=31){
   float density=activity.getResources().getDisplayMetrics().density;
   int inherited=Math.min(96,Math.max(1,Math.round(32*density)));
   int radius=blurred?BackdropBlurPolicy.radiusPx(AppearancePreferences.blurDp(activity),density,inherited):0;
   try{window.setBackgroundBlurRadius(radius);}catch(RuntimeException unavailable){if(blurred){update(false);return;}}
  }
  applyBars(activity);
 }
 /** Keep ordinary text readable over any wallpaper without reading wallpaper pixels. */
 static int[] backgroundColors(boolean dark,int accent,boolean blurred){
  int neutral=dark?Color.BLACK:Color.WHITE,alpha=blurred?0xb3:0xed;
  return new int[]{
    (ThemeSupport.mix(neutral,accent,.12f)&0xffffff)|(alpha<<24),
    (ThemeSupport.mix(neutral,accent,.06f)&0xffffff)|(Math.min(255,alpha+8)<<24),
    (ThemeSupport.mix(neutral,accent,.02f)&0xffffff)|(alpha<<24)};
 }
 static int[] backgroundColors(android.content.Context context,boolean blurred){
  if(ThemeSupport.isOledBlack(context))return new int[]{Color.BLACK,Color.BLACK,Color.BLACK};
  ThemeStyle style=InterfaceTheme.current(context);
  if(style==ThemeStyle.CLASSIC)return backgroundColors(ThemeSupport.isDark(context),ThemeSupport.accent(context),blurred);
  int base=ThemeSupport.canvasColor(context);
  if(ThemeSupport.opaqueMaterial(context))return new int[]{base|0xff000000,base|0xff000000,base|0xff000000};
  int alpha=blurred?0xd9:0xf5;
  return new int[]{(ThemeSupport.mix(base,ThemeSupport.secondaryAccent(context),.035f)&0xffffff)|(alpha<<24),
    (base&0xffffff)|(Math.min(255,alpha+6)<<24),
    (ThemeSupport.mix(base,ThemeSupport.tertiaryAccent(context),.025f)&0xffffff)|(alpha<<24)};
 }
 /** Choose the ink with strongest worst-case contrast across glass stops/backdrops. */
 static int contrastingText(int... colors){
  double black=Double.POSITIVE_INFINITY,white=Double.POSITIVE_INFINITY;
  for(int color:colors)for(int backing:new int[]{Color.BLACK,Color.WHITE}){
   int composite=ColorUtils.compositeColors(color,backing);
   black=Math.min(black,ColorUtils.calculateContrast(Color.BLACK,composite));
   white=Math.min(white,ColorUtils.calculateContrast(Color.WHITE,composite));
  }
  return black>=white?Color.BLACK:Color.WHITE;
 }
 public static int textColor(boolean dark,int accent){
  int[] blurred=backgroundColors(dark,accent,true),fallback=backgroundColors(dark,accent,false);
  return contrastingText(blurred[0],blurred[1],blurred[2],fallback[0],fallback[1],fallback[2]);
 }
 public static int textColor(android.content.Context context){
  if(ThemeSupport.isOledBlack(context))return Color.WHITE;
  if(InterfaceTheme.current(context)==ThemeStyle.CLASSIC)return textColor(ThemeSupport.isDark(context),ThemeSupport.accent(context));
  int[] blurred=backgroundColors(context,true),fallback=backgroundColors(context,false);
  return contrastingText(blurred[0],blurred[1],blurred[2],fallback[0],fallback[1],fallback[2]);
 }
 /** Called again after Compose's theme side effect, which otherwise overwrites icons. */
 public static void applyBars(Activity activity){
  if(!(activity instanceof com.plasticbuild.ripple.MainActivity))return;
  Window window=activity.getWindow();View decor=window.getDecorView();boolean light=ThemeSupport.settingsText(activity)==Color.BLACK;
  window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
  window.setStatusBarColor(Color.TRANSPARENT);window.setNavigationBarColor(Color.TRANSPARENT);
  window.setStatusBarContrastEnforced(false);window.setNavigationBarContrastEnforced(false);
  int flags=decor.getSystemUiVisibility()&~(View.SYSTEM_UI_FLAG_FULLSCREEN|View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
  if(light)flags|=View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
  decor.setSystemUiVisibility(flags);
  if(Build.VERSION.SDK_INT>=30){WindowInsetsController control=window.getInsetsController();if(control!=null){
   int mask=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS|WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
   control.setSystemBarsAppearance(light?mask:0,mask);control.show(WindowInsets.Type.systemBars());
  }}
 }
}
