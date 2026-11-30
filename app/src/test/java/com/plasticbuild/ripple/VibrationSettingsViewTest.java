package com.plasticbuild.ripple;
import android.content.Context;
import android.os.Vibrator;
import android.view.View;
import android.widget.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowSeekBar;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowVibrator;
import static org.junit.Assert.*;
@RunWith(RobolectricTestRunner.class) @Config(sdk=35)
public class VibrationSettingsViewTest {
 @Test public void eachToggleAndIntensityPersistWithoutMotorSideEffects(){
  Context c=RuntimeEnvironment.getApplication();c.getSharedPreferences("circle_custom",0).edit().clear().commit();ShadowVibrator motor=Shadow.<ShadowVibrator>extract((Vibrator)c.getSystemService(Context.VIBRATOR_SERVICE));motor.setHasVibrator(true);
  VibrationSettingsView view=new VibrationSettingsView(c);LinearLayout details=(LinearLayout)view.getChildAt(0);assertEquals(View.VISIBLE,details.getVisibility());
  assertEquals("Activation",((Switch)((LinearLayout)details.getChildAt(0)).getChildAt(0)).getText().toString());
  assertEquals("Toolbar taps",((Switch)((LinearLayout)details.getChildAt(1)).getChildAt(0)).getText().toString());
  assertEquals("While drawing",((Switch)((LinearLayout)details.getChildAt(2)).getChildAt(0)).getText().toString());
  int[] values={71,13,42};for(int i=0;i<3;i++){LinearLayout group=(LinearLayout)details.getChildAt(i);Switch toggle=(Switch)group.getChildAt(0);SeekBar slider=(SeekBar)group.getChildAt(2);assertFalse(toggle.isHapticFeedbackEnabled());assertFalse(slider.isHapticFeedbackEnabled());slider.setProgress(values[i]);Shadow.<ShadowSeekBar>extract(slider).getOnSeekBarChangeListener().onProgressChanged(slider,values[i],true);}
  Switch toolbar=(Switch)((LinearLayout)details.getChildAt(1)).getChildAt(0);toolbar.performClick();assertFalse(FeedbackHaptics.toolbarEnabled(c));assertTrue(FeedbackHaptics.activationEnabled(c));assertTrue(FeedbackHaptics.drawingEnabled(c));assertEquals(71,FeedbackHaptics.activationStrengthPercent(c));assertEquals(13,FeedbackHaptics.toolbarStrengthPercent(c));assertEquals(42,FeedbackHaptics.drawingStrengthPercent(c));view.refresh();assertFalse(motor.isVibrating());
  VibrationSettingsView reopened=new VibrationSettingsView(c);LinearLayout saved=(LinearLayout)reopened.getChildAt(0);for(int i=0;i<3;i++){LinearLayout group=(LinearLayout)saved.getChildAt(i);Switch toggle=(Switch)group.getChildAt(0);SeekBar slider=(SeekBar)group.getChildAt(2);assertEquals(i!=1,toggle.isChecked());assertEquals(i!=1,slider.isEnabled());assertEquals(values[i],slider.getProgress());}
 }
}
