package com.plasticbuild.ripple;
import android.content.Context;
import android.content.ContextWrapper;
import android.media.AudioAttributes;
import android.os.Looper;
import android.os.VibrationAttributes;
import android.os.Vibrator;
import android.provider.Settings;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowVibrator;
import org.robolectric.util.ReflectionHelpers;
import java.time.Duration;
import java.util.List;
import static org.junit.Assert.*;
@RunWith(RobolectricTestRunner.class) @Config(sdk=35)
public class FeedbackHapticsTest {
 private Context context;private Vibrator vibrator;private ShadowVibrator motor;
 @Before public void setup(){context=RuntimeEnvironment.getApplication();context.getSharedPreferences("circle_custom",0).edit().clear().commit();Settings.System.putInt(context.getContentResolver(),Settings.System.HAPTIC_FEEDBACK_ENABLED,1);vibrator=(Vibrator)context.getSystemService(Context.VIBRATOR_SERVICE);motor=Shadow.<ShadowVibrator>extract(vibrator);motor.setHasVibrator(true);motor.setHasAmplitudeControl(true);}
 @Test public void defaultsAreThreeIndependentFullStrengthEvents(){assertTrue(FeedbackHaptics.activationEnabled(context));assertTrue(FeedbackHaptics.toolbarEnabled(context));assertTrue(FeedbackHaptics.drawingEnabled(context));assertEquals(100,FeedbackHaptics.activationStrengthPercent(context));assertEquals(100,FeedbackHaptics.toolbarStrengthPercent(context));assertEquals(100,FeedbackHaptics.drawingStrengthPercent(context));assertTrue(context.getSharedPreferences("circle_custom",0).getAll().isEmpty());}
 @Test public void savedGentleZeroAndMixedStrengthsAreNotOverriddenByNewDefaults(){
  context.getSharedPreferences("circle_custom",0).edit().putInt("vibration_activation_strength_percent",35).putInt("vibration_toolbar_strength_percent",0).putInt("vibration_drawing_strength_percent",81).commit();
  assertEquals(35,FeedbackHaptics.activationStrengthPercent(context));assertEquals(0,FeedbackHaptics.toolbarStrengthPercent(context));assertEquals(81,FeedbackHaptics.drawingStrengthPercent(context));
  assertEquals(3,context.getSharedPreferences("circle_custom",0).getAll().size());
 }
 @Test public void oldSharedGentleStrengthStillAppliesToUnsetControls(){
  context.getSharedPreferences("circle_custom",0).edit().putInt("vibration_strength_percent",35).putInt("vibration_toolbar_strength_percent",80).commit();
  assertEquals(35,FeedbackHaptics.activationStrengthPercent(context));assertEquals(80,FeedbackHaptics.toolbarStrengthPercent(context));assertEquals(35,FeedbackHaptics.drawingStrengthPercent(context));
  assertEquals(2,context.getSharedPreferences("circle_custom",0).getAll().size());
 }
 @Test public void defaultAmplitudeIsFullForActivationToolbarAndDrawing(){
  FeedbackHaptics.onActivation(context);assertEquals(1f,recordedAmplitude(),.001f);vibrator.cancel();
  FeedbackHaptics.onToolbarPress(context);assertEquals(1f,recordedAmplitude(),.001f);vibrator.cancel();
  FeedbackHaptics.DrawingFeedback drawing=FeedbackHaptics.createDrawingFeedback(context);drawing.start();assertEquals(1f,recordedAmplitude(),.001f);drawing.stop();
 }
 @Test public void togglesAreIndependentAndPersist(){
  FeedbackHaptics.setActivationEnabled(context,false);FeedbackHaptics.onActivation(context);assertFalse(motor.isVibrating());FeedbackHaptics.onToolbarPress(context);assertTrue(motor.isVibrating());vibrator.cancel();
  FeedbackHaptics.setToolbarEnabled(context,false);FeedbackHaptics.onToolbarPress(context);assertFalse(motor.isVibrating());FeedbackHaptics.DrawingFeedback draw=FeedbackHaptics.createDrawingFeedback(context);draw.start();assertTrue(motor.isVibrating());draw.stop();
  FeedbackHaptics.setDrawingEnabled(context,false);draw.start();assertFalse(motor.isVibrating());FeedbackHaptics.setActivationEnabled(context,true);FeedbackHaptics.onActivation(context);assertTrue(motor.isVibrating());assertFalse(FeedbackHaptics.toolbarEnabled(context.getApplicationContext()));assertFalse(FeedbackHaptics.drawingEnabled(context.getApplicationContext()));
 }
 @Test public void legacyStrengthMigratesWithoutCouplingNewSliders(){
  context.getSharedPreferences("circle_custom",0).edit().putInt("vibration_strength_percent",66).putBoolean("vibration_drawing_start",false).commit();
  assertEquals(66,FeedbackHaptics.activationStrengthPercent(context));assertEquals(66,FeedbackHaptics.toolbarStrengthPercent(context));assertEquals(66,FeedbackHaptics.drawingStrengthPercent(context));assertFalse(FeedbackHaptics.drawingEnabled(context));
  FeedbackHaptics.setActivationStrengthPercent(context,73);assertEquals(66,FeedbackHaptics.toolbarStrengthPercent(context));assertEquals(66,FeedbackHaptics.drawingStrengthPercent(context));FeedbackHaptics.setToolbarStrengthPercent(context,11);FeedbackHaptics.setDrawingStrengthPercent(context,84);
  assertEquals(73,FeedbackHaptics.activationStrengthPercent(context.getApplicationContext()));assertEquals(11,FeedbackHaptics.toolbarStrengthPercent(context.getApplicationContext()));assertEquals(84,FeedbackHaptics.drawingStrengthPercent(context.getApplicationContext()));
 }
 @Test public void strengthClampsAndZeroSuppressesEvents(){FeedbackHaptics.setActivationStrengthPercent(context,150);FeedbackHaptics.setToolbarStrengthPercent(context,-10);FeedbackHaptics.setDrawingStrengthPercent(context,120);assertEquals(100,FeedbackHaptics.activationStrengthPercent(context));assertEquals(0,FeedbackHaptics.toolbarStrengthPercent(context));assertEquals(100,FeedbackHaptics.drawingStrengthPercent(context));FeedbackHaptics.setActivationStrengthPercent(context,0);FeedbackHaptics.setDrawingStrengthPercent(context,0);FeedbackHaptics.onActivation(context);FeedbackHaptics.onToolbarPress(context);FeedbackHaptics.createDrawingFeedback(context).start();assertFalse(motor.isVibrating());}
 @Test public void systemTouchVibrationOffSuppressesAllEvents(){Settings.System.putInt(context.getContentResolver(),Settings.System.HAPTIC_FEEDBACK_ENABLED,0);FeedbackHaptics.onActivation(context);FeedbackHaptics.onToolbarPress(context);FeedbackHaptics.createDrawingFeedback(context).start();assertFalse(motor.isVibrating());}
 @Test public void unavailableMotorAndMissingServiceAreSafe(){motor.setHasVibrator(false);FeedbackHaptics.onActivation(context);FeedbackHaptics.onToolbarPress(context);FeedbackHaptics.createDrawingFeedback(context).start();assertFalse(motor.isVibrating());Context noService=new ContextWrapper(context){@Override public Object getSystemService(String name){return Context.VIBRATOR_SERVICE.equals(name)?null:super.getSystemService(name);}};FeedbackHaptics.onToolbarPress(noService);FeedbackHaptics.DrawingFeedback draw=FeedbackHaptics.createDrawingFeedback(noService);draw.start();draw.stop();assertFalse(motor.isVibrating());}
 @Test public void toolbarPulseIsSingleShortTouchAndStops(){FeedbackHaptics.onToolbarPress(context);assertTrue(motor.isVibrating());assertEquals(18,motor.getMilliseconds());assertEquals(-1,motor.getRepeat());assertEquals(VibrationAttributes.USAGE_TOUCH,((VibrationAttributes)motor.getVibrationAttributesFromLastVibration()).getUsage());Shadow.<ShadowLooper>extract(Looper.getMainLooper()).idleFor(Duration.ofMillis(24));assertFalse(motor.isVibrating());}
 @Test public void fixedAmplitudeMotorUsesEachPulseStrength(){motor.setHasAmplitudeControl(false);FeedbackHaptics.setActivationStrengthPercent(context,1);FeedbackHaptics.setToolbarStrengthPercent(context,100);FeedbackHaptics.onActivation(context);assertEquals(12,motor.getMilliseconds());vibrator.cancel();FeedbackHaptics.onToolbarPress(context);assertEquals(24,motor.getMilliseconds());}
 @Test @Config(sdk=29) public void androidTenUsesTouchAudioPolicyForPulseAndDrawing(){FeedbackHaptics.onActivation(context);assertTrue(motor.isVibrating());assertEquals(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,motor.getAudioAttributesFromLastVibration().getUsage());assertEquals(18,motor.getMilliseconds());vibrator.cancel();FeedbackHaptics.DrawingFeedback draw=FeedbackHaptics.createDrawingFeedback(context);draw.start();assertEquals(0,motor.getRepeat());assertEquals(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,motor.getAudioAttributesFromLastVibration().getUsage());draw.stop();assertFalse(motor.isVibrating());}
 @Test public void drawingRepeatsOnHardwareUntilStoppedAndStartIsIdempotent(){
  final int[] queries={0};Context counted=new ContextWrapper(context){@Override public Object getSystemService(String name){if(Context.VIBRATOR_SERVICE.equals(name))queries[0]++;return super.getSystemService(name);}};
  FeedbackHaptics.DrawingFeedback draw=FeedbackHaptics.createDrawingFeedback(counted);draw.start();draw.start();assertEquals(1,queries[0]);assertEquals(0,motor.getRepeat());assertArrayEquals(new long[]{18,24},motor.getPattern());Shadow.<ShadowLooper>extract(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));assertTrue(motor.isVibrating());draw.stop();draw.stop();assertFalse(motor.isVibrating());draw.start();assertEquals(2,queries[0]);assertTrue(motor.isVibrating());draw.stop();
 }
 @Test public void drawingFallbackIntensityChangesHardwarePattern(){motor.setHasAmplitudeControl(false);FeedbackHaptics.DrawingFeedback draw=FeedbackHaptics.createDrawingFeedback(context);FeedbackHaptics.setDrawingStrengthPercent(context,1);draw.start();assertArrayEquals(new long[]{12,24},motor.getPattern());assertEquals(0,motor.getRepeat());draw.stop();FeedbackHaptics.setDrawingStrengthPercent(context,100);draw.start();assertArrayEquals(new long[]{24,24},motor.getPattern());draw.stop();}
 @Test public void inactiveDrawingStopDoesNotCancelToolbarTap(){FeedbackHaptics.DrawingFeedback draw=FeedbackHaptics.createDrawingFeedback(context);FeedbackHaptics.onToolbarPress(context);draw.stop();assertTrue(motor.isVibrating());}
 @Test public void eachHardwareEventUsesItsOwnAmplitude(){FeedbackHaptics.setActivationStrengthPercent(context,73);FeedbackHaptics.setToolbarStrengthPercent(context,11);FeedbackHaptics.setDrawingStrengthPercent(context,84);FeedbackHaptics.onActivation(context);assertEquals(.73f,recordedAmplitude(),.005f);vibrator.cancel();FeedbackHaptics.onToolbarPress(context);assertEquals(.11f,recordedAmplitude(),.005f);vibrator.cancel();FeedbackHaptics.DrawingFeedback draw=FeedbackHaptics.createDrawingFeedback(context);draw.start();assertEquals(.84f,recordedAmplitude(),.005f);draw.stop();}
 private float recordedAmplitude(){List<?> segments=ReflectionHelpers.getStaticField(ShadowVibrator.class,"vibrationEffectSegments");return ReflectionHelpers.callInstanceMethod(segments.get(0),"getAmplitude");}
}
