package com.plasticbuild.ripple;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.os.Build;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;

/** Touch feedback only at user events; drawing repeats on hardware until stopped. */
public final class FeedbackHaptics {
 private static final String ACTIVATION="vibration_activation",TOOLBAR="vibration_toolbar",DRAWING="vibration_drawing_start";
 private static final String ACTIVATION_STRENGTH="vibration_activation_strength_percent",TOOLBAR_STRENGTH="vibration_toolbar_strength_percent",DRAWING_STRENGTH="vibration_drawing_strength_percent",LEGACY_STRENGTH="vibration_strength_percent";
 private FeedbackHaptics(){}
 private static SharedPreferences prefs(Context c){return c.getSharedPreferences("circle_custom",Context.MODE_PRIVATE);}
 private static int clamp(int n){return Math.max(0,Math.min(100,n));}
 private static boolean enabled(Context c,String key){return prefs(c).getBoolean(key,true);}
 private static int strength(Context c,String key){SharedPreferences p=prefs(c);return clamp(p.getInt(key,p.getInt(LEGACY_STRENGTH,100)));}
 private static void setEnabled(Context c,String key,boolean value){prefs(c).edit().putBoolean(key,value).apply();}
 private static void setStrength(Context c,String key,int value){prefs(c).edit().putInt(key,clamp(value)).apply();}
 public static boolean activationEnabled(Context c){return enabled(c,ACTIVATION);}
 public static boolean toolbarEnabled(Context c){return enabled(c,TOOLBAR);}
 public static boolean drawingEnabled(Context c){return enabled(c,DRAWING);}
 public static int activationStrengthPercent(Context c){return strength(c,ACTIVATION_STRENGTH);}
 public static int toolbarStrengthPercent(Context c){return strength(c,TOOLBAR_STRENGTH);}
 public static int drawingStrengthPercent(Context c){return strength(c,DRAWING_STRENGTH);}
 public static void setActivationEnabled(Context c,boolean value){setEnabled(c,ACTIVATION,value);}
 public static void setToolbarEnabled(Context c,boolean value){setEnabled(c,TOOLBAR,value);}
 public static void setDrawingEnabled(Context c,boolean value){setEnabled(c,DRAWING,value);}
 public static void setActivationStrengthPercent(Context c,int value){setStrength(c,ACTIVATION_STRENGTH,value);}
 public static void setToolbarStrengthPercent(Context c,int value){setStrength(c,TOOLBAR_STRENGTH,value);}
 public static void setDrawingStrengthPercent(Context c,int value){setStrength(c,DRAWING_STRENGTH,value);}
 public static void onActivation(Context c){if(activationEnabled(c))pulse(c,activationStrengthPercent(c));}
 public static void onToolbarPress(Context c){if(toolbarEnabled(c))pulse(c,toolbarStrengthPercent(c));}
 public static DrawingFeedback createDrawingFeedback(Context c){return new DrawingFeedback(c);}
 private static Vibrator readyMotor(Context c,int strength){
  if(strength==0||Settings.System.getInt(c.getContentResolver(),Settings.System.HAPTIC_FEEDBACK_ENABLED,1)==0)return null;
  Vibrator v=(Vibrator)c.getSystemService(Context.VIBRATOR_SERVICE);return v!=null&&v.hasVibrator()?v:null;
 }
 private static int amplitude(boolean controlled,int strength){return controlled?Math.max(1,Math.round(255*strength/100f)):VibrationEffect.DEFAULT_AMPLITUDE;}
 private static long duration(boolean controlled,int strength){return controlled?18:12+Math.round(12*strength/100f);}
 private static void play(Vibrator v,VibrationEffect effect){
  if(Build.VERSION.SDK_INT>=33)v.vibrate(effect,new VibrationAttributes.Builder().setUsage(VibrationAttributes.USAGE_TOUCH).build());
  else v.vibrate(effect,new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build());
 }
 private static void pulse(Context c,int strength){
  try{Vibrator v=readyMotor(c,strength);if(v==null)return;boolean controlled=v.hasAmplitudeControl();play(v,VibrationEffect.createOneShot(duration(controlled,strength),amplitude(controlled,strength)));}
  catch(SecurityException|IllegalArgumentException ignored){}
 }
 /** Owned by the drawing view. start/stop are idempotent; no timers or polling. */
 public static final class DrawingFeedback {
  private final Context context;private Vibrator active;
  private DrawingFeedback(Context c){context=c;}
  public void start(){
   if(active!=null||!drawingEnabled(context))return;
   try{
    int strength=drawingStrengthPercent(context);Vibrator v=readyMotor(context,strength);if(v==null)return;
    boolean controlled=v.hasAmplitudeControl();
    VibrationEffect effect=VibrationEffect.createWaveform(new long[]{duration(controlled,strength),24},new int[]{amplitude(controlled,strength),0},0);
    play(v,effect);active=v;
   }catch(SecurityException|IllegalArgumentException ignored){}
  }
  public void stop(){Vibrator v=active;active=null;if(v!=null)try{v.cancel();}catch(SecurityException ignored){}}
 }
}
