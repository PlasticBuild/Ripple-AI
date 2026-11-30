package com.plasticbuild.ripple;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.widget.*;

/** Each event has its own toggle and intensity, without preview vibration. */
public final class VibrationSettingsView extends LinearLayout {
 private final LinearLayout details;
 private final Switch[] toggles=new Switch[3];private final SeekBar[] sliders=new SeekBar[3];private final TextView[] strengths=new TextView[3];
 private final TextView note;private boolean binding;
 public VibrationSettingsView(Context c){
  super(c);setOrientation(VERTICAL);
  details=new LinearLayout(c);details.setOrientation(VERTICAL);details.setPadding(dp(16),dp(8),dp(16),dp(12));
  String[] labels={"Activation","Toolbar taps","While drawing"};
  for(int i=0;i<3;i++){
   final int event=i;LinearLayout group=new LinearLayout(c);group.setOrientation(VERTICAL);group.setPadding(0,i==0?0:dp(8),0,0);
   Switch toggle=new Switch(c);toggles[i]=toggle;toggle.setText(labels[i]);toggle.setTextSize(15);toggle.setPadding(0,dp(10),0,dp(6));toggle.setMinHeight(dp(48));toggle.setHapticFeedbackEnabled(false);group.addView(toggle,new LayoutParams(-1,-2));
   TextView strength=new TextView(c);strengths[i]=strength;strength.setTextSize(14);group.addView(strength,new LayoutParams(-1,-2));
   SeekBar slider=new SeekBar(c);sliders[i]=slider;slider.setMax(100);slider.setHapticFeedbackEnabled(false);slider.setContentDescription(labels[i]+" vibration intensity");group.addView(slider,new LayoutParams(-1,dp(48)));details.addView(group,new LayoutParams(-1,-2));
   toggle.setOnCheckedChangeListener((button,enabled)->{slider.setEnabled(enabled);if(!binding)setEnabled(event,enabled);});
   slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
    public void onProgressChanged(SeekBar bar,int progress,boolean fromUser){strength.setText("Intensity: "+progress+"%");if(!binding&&fromUser)setStrength(event,progress);}
    public void onStartTrackingTouch(SeekBar bar){}public void onStopTrackingTouch(SeekBar bar){}
   });
  }
  note=new TextView(c);note.setText("Activation and toolbar use short taps. Drawing repeats gently until you lift your finger. 0% turns that vibration off. Your phone's touch-vibration setting also applies.");note.setTextSize(13);note.setPadding(0,dp(8),0,0);details.addView(note,new LayoutParams(-1,-2));addView(details,new LayoutParams(-1,-2));refresh();
 }
 private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
 private boolean enabled(int event){return event==0?FeedbackHaptics.activationEnabled(getContext()):event==1?FeedbackHaptics.toolbarEnabled(getContext()):FeedbackHaptics.drawingEnabled(getContext());}
 private int strength(int event){return event==0?FeedbackHaptics.activationStrengthPercent(getContext()):event==1?FeedbackHaptics.toolbarStrengthPercent(getContext()):FeedbackHaptics.drawingStrengthPercent(getContext());}
 private void setEnabled(int event,boolean value){if(event==0)FeedbackHaptics.setActivationEnabled(getContext(),value);else if(event==1)FeedbackHaptics.setToolbarEnabled(getContext(),value);else FeedbackHaptics.setDrawingEnabled(getContext(),value);}
 private void setStrength(int event,int value){if(event==0)FeedbackHaptics.setActivationStrengthPercent(getContext(),value);else if(event==1)FeedbackHaptics.setToolbarStrengthPercent(getContext(),value);else FeedbackHaptics.setDrawingStrengthPercent(getContext(),value);}
 public void refresh(){
  binding=true;try{for(int i=0;i<3;i++){toggles[i].setChecked(enabled(i));sliders[i].setEnabled(enabled(i));sliders[i].setProgress(strength(i));strengths[i].setText("Intensity: "+sliders[i].getProgress()+"%");}}finally{binding=false;}
  int text=ThemeSupport.text(getContext()),accent=ThemeSupport.accent(getContext());
  details.setBackground(ThemeSupport.glassDrawable(getContext()));note.setTextColor(text);
  ColorStateList thumbs=new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked},new int[]{}},new int[]{accent,text});
  ColorStateList tracks=new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked},new int[]{}},new int[]{(accent&0xffffff)|0x80000000,(text&0xffffff)|0x40000000});
  ColorStateList sliderTint=new ColorStateList(new int[][]{new int[]{android.R.attr.state_enabled},new int[]{}},new int[]{accent,(accent&0xffffff)|0x60000000});
  for(int i=0;i<3;i++){toggles[i].setTextColor(text);toggles[i].setThumbTintList(thumbs);toggles[i].setTrackTintList(tracks);strengths[i].setTextColor(text);sliders[i].setProgressTintList(sliderTint);sliders[i].setThumbTintList(sliderTint);sliders[i].setProgressBackgroundTintList(ColorStateList.valueOf((text&0xffffff)|0x40000000));}
 }
 @Override protected void onConfigurationChanged(Configuration c){super.onConfigurationChanged(c);refresh();}
 @Override public void onWindowFocusChanged(boolean focused){super.onWindowFocusChanged(focused);if(focused)refresh();}
}
