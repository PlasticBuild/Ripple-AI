package com.plasticbuild.ripple;
import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
public class SettingsAccessTest {
 @Test public void backIconAndTextShareVerticalCenterAndAction(){
  Context context=RuntimeEnvironment.getApplication();SettingsAccess settings=new SettingsAccess(context,true);final boolean[] pressed={false};
  settings.bind(true,true,()->pressed[0]=true,()->{});
  LinearLayout back=(LinearLayout)settings.getChildAt(0);
  back.measure(View.MeasureSpec.makeMeasureSpec(600,View.MeasureSpec.AT_MOST),View.MeasureSpec.makeMeasureSpec(144,View.MeasureSpec.EXACTLY));
  back.layout(0,0,back.getMeasuredWidth(),back.getMeasuredHeight());
  View icon=back.getChildAt(0),label=back.getChildAt(1);
  assertEquals((icon.getTop()+icon.getBottom())/2f,(label.getTop()+label.getBottom())/2f,1f);
  assertEquals(back.getHeight()/2f,(icon.getTop()+icon.getBottom())/2f,1f);back.performClick();assertTrue(pressed[0]);
 }
}
