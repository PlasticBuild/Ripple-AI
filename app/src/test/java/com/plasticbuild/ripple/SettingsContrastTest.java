package com.plasticbuild.ripple;

import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Color;
import androidx.core.graphics.ColorUtils;
import com.plasticbuild.ripple.MainActivity;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class SettingsContrastTest {
    @Test public void textContrastSurvivesOppositeWallpaperAndEveryAccent() {
        for (boolean dark : new boolean[] {false, true}) for (boolean blurred : new boolean[] {false, true}) {
            for (int accent : new int[] {Color.WHITE, Color.BLACK, Color.RED, Color.BLUE, Color.GREEN, 0xffa8d8fa, 0xffd0bcff}) {
                int text = SettingsWindow.textColor(dark, accent);
                for (int stop : SettingsWindow.backgroundColors(dark, accent, blurred)) {
                    assertTrue(Color.alpha(stop) >= 0xb3);
                    for (int wallpaper : new int[] {Color.WHITE, Color.BLACK, Color.RED, Color.BLUE, Color.GREEN}) {
                        int background = ColorUtils.compositeColors(stop, wallpaper);
                        assertTrue("Unreadable glass/text combination", ColorUtils.calculateContrast(text, background) >= 4.5);
                    }
                }
            }
        }
    }

    @Test public void noBlurFallbackRetainsStrongerCoverage() {
        int[] blur = SettingsWindow.backgroundColors(true, 0xffa8d8fa, true);
        int[] fallback = SettingsWindow.backgroundColors(true, 0xffa8d8fa, false);
        for (int i = 0; i < blur.length; i++) {
            assertTrue(Color.alpha(fallback[i]) > Color.alpha(blur[i]));
            assertEquals(blur[i] & 0xffffff, fallback[i] & 0xffffff);
        }
    }

    @Test @Config(qualifiers = "night") public void darkSettingsUseWhiteWithoutChangingOtherContexts() {
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        assertEquals(SettingsWindow.textColor(ThemeSupport.isDark(activity),ThemeSupport.accent(activity)), ThemeSupport.text(new ContextWrapper(activity)));
        Context application = RuntimeEnvironment.getApplication();
        assertEquals(0xfff5f5f7, ThemeSupport.text(application));
    }

    @Test @Config(qualifiers = "notnight") public void lightSettingsUseBlackWithoutChangingOtherContexts() {
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        assertEquals(SettingsWindow.textColor(ThemeSupport.isDark(activity),ThemeSupport.accent(activity)), ThemeSupport.text(new ContextWrapper(activity)));
        assertEquals(0xff18191c, ThemeSupport.text(RuntimeEnvironment.getApplication()));
    }
    @Test public void inkChangesWithPaintRatherThanThemeAssumptions() {
        assertEquals(Color.WHITE, SettingsWindow.contrastingText(Color.BLACK, 0xff202030));
        assertEquals(Color.BLACK, SettingsWindow.contrastingText(Color.WHITE, 0xffeffaff));
        assertEquals(Color.WHITE, SettingsWindow.contrastingText(0xb3000000));
        assertEquals(Color.BLACK, SettingsWindow.contrastingText(0xb3ffffff));
        assertEquals(Color.BLACK, SettingsWindow.contrastingText(0xff777777));
    }
}
