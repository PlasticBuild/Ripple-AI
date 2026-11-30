package com.plasticbuild.ripple;

import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.VectorDrawable;
import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.content.res.XmlResourceParser;
import org.xmlpull.v1.XmlPullParser;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.plasticbuild.ripple.R;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
public class LauncherIconTest {
    private static final String ANDROID = "http://schemas.android.com/apk/res/android";

    private AdaptiveIconDrawable icon(int resource) {
        Drawable icon = RuntimeEnvironment.getApplication().getDrawable(resource);
        assertTrue(icon instanceof AdaptiveIconDrawable);
        return (AdaptiveIconDrawable) icon;
    }

    @Test @Config(sdk = 29) public void launcherAndRoundIconUsePaddedVectorMarkOnMinimumSdk() throws Exception {
        for (int resource : new int[] {R.mipmap.ic_launcher, R.mipmap.ic_launcher_round}) {
            AdaptiveIconDrawable icon = icon(resource);
            assertTrue(icon.getForeground() instanceof VectorDrawable);
            assertTrue(icon.getBackground() instanceof ColorDrawable);
            assertEquals(Color.rgb(245, 249, 255), ((ColorDrawable) icon.getBackground()).getColor());
        }
        assertPaddedVector(R.drawable.cts_launcher_foreground);
        assertPaddedVector(R.drawable.cts_launcher_monochrome);
    }

    /** Inspect coordinates rather than legacy Robolectric's stubbed rendered pixels. */
    private void assertPaddedVector(int resource) throws Exception {
        float width = 0, height = 0, scale = 0, tx = 0, ty = 0;
        List<float[]> paths = new ArrayList<>();
        List<Float> strokes = new ArrayList<>();
        try (XmlResourceParser xml = RuntimeEnvironment.getApplication().getResources().getXml(resource)) {
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.getEventType() != XmlPullParser.START_TAG) continue;
                if (xml.getName().equals("vector")) {
                    width = xml.getAttributeFloatValue(ANDROID, "viewportWidth", 0);
                    height = xml.getAttributeFloatValue(ANDROID, "viewportHeight", 0);
                } else if (xml.getName().equals("group")) {
                    scale = xml.getAttributeFloatValue(ANDROID, "scaleX", 1);
                    assertEquals(scale, xml.getAttributeFloatValue(ANDROID, "scaleY", 1), 0.0001f);
                    tx = xml.getAttributeFloatValue(ANDROID, "translateX", 0);
                    ty = xml.getAttributeFloatValue(ANDROID, "translateY", 0);
                } else if (xml.getName().equals("path")) {
                    String data = xml.getAttributeValue(ANDROID, "pathData");
                    // These paths use absolute move/line/cubic commands. Their control
                    // points bound the curves, so checking this hull is conservative.
                    assertTrue(data.replaceAll("[MLCZmlcz0-9.,\\s+-]", "").isEmpty());
                    assertEquals(data, data.toUpperCase(java.util.Locale.ROOT));
                    Matcher numbers = Pattern.compile("[-+]?(?:\\d*\\.)?\\d+").matcher(data);
                    List<Float> coordinates = new ArrayList<>();
                    while (numbers.find()) coordinates.add(Float.parseFloat(numbers.group()));
                    assertEquals(0, coordinates.size() % 2);
                    float[] points = new float[coordinates.size()];
                    for (int i = 0; i < points.length; i++) points[i] = coordinates.get(i);
                    paths.add(points);
                    strokes.add(xml.getAttributeFloatValue(ANDROID, "strokeWidth", 0));
                }
            }
        }
        assertEquals(108, width, 0.001f);
        assertEquals(width, height, 0.001f);
        assertEquals(4, paths.size());
        assertTrue(scale > 0 && scale < 1);
        float left = Float.POSITIVE_INFINITY, top = left;
        float right = Float.NEGATIVE_INFINITY, bottom = right;
        for (int p = 0; p < paths.size(); p++) {
            float[] points = paths.get(p);
            float padding = strokes.get(p) / 2;
            for (int i = 0; i < points.length; i += 2) {
                left = Math.min(left, tx + (points[i] - padding) * scale);
                right = Math.max(right, tx + (points[i] + padding) * scale);
                top = Math.min(top, ty + (points[i + 1] - padding) * scale);
                bottom = Math.max(bottom, ty + (points[i + 1] + padding) * scale);
            }
        }
        // The entire mark fits Android's central 66dp safe circle and is centered.
        assertEquals(width / 2, (left + right) / 2, 1f);
        assertEquals(height / 2, (top + bottom) / 2, 1f);
        for (float x : new float[] {left, right}) for (float y : new float[] {top, bottom}) {
            assertTrue("Mark extends outside adaptive icon safe zone", Math.hypot(x - width / 2, y - height / 2) <= 33);
        }
        float[] handle = paths.get(0), ring = paths.get(1);
        assertEquals(4, handle.length);
        float ringLeft = Float.POSITIVE_INFINITY, ringTop = ringLeft;
        float ringRight = Float.NEGATIVE_INFINITY, ringBottom = ringRight;
        for (int i = 0; i < ring.length; i += 2) {
            ringLeft = Math.min(ringLeft, ring[i]); ringRight = Math.max(ringRight, ring[i]);
            ringTop = Math.min(ringTop, ring[i + 1]); ringBottom = Math.max(ringBottom, ring[i + 1]);
        }
        float radialX = handle[0] - (ringLeft + ringRight) / 2;
        float radialY = handle[1] - (ringTop + ringBottom) / 2;
        float handleX = handle[2] - handle[0], handleY = handle[3] - handle[1];
        assertTrue("Handle must extend outwards from the ring", radialX * handleX + radialY * handleY > 0);
        assertTrue("Magnifier handle is off center", Math.abs(radialX * handleY - radialY * handleX)
            / (Math.hypot(radialX, radialY) * Math.hypot(handleX, handleY)) < 0.03);
    }

    @Test @Config(sdk = 33) public void themedIconsProvideASeparateMonochromeLayer() {
        for (int resource : new int[] {R.mipmap.ic_launcher, R.mipmap.ic_launcher_round}) {
            AdaptiveIconDrawable icon = icon(resource);
            assertNotNull(icon.getMonochrome());
            assertTrue(icon.getMonochrome() instanceof VectorDrawable);
            assertNotSame(icon.getForeground(), icon.getMonochrome());
            assertEquals(Color.rgb(245, 249, 255), ((ColorDrawable) icon.getBackground()).getColor());
        }
    }

    @Test @Config(sdk = 35) public void quickSettingsUsesTheNewMonochromeMark() throws PackageManager.NameNotFoundException {
        android.app.Application app = RuntimeEnvironment.getApplication();
        assertEquals(R.drawable.cts_launcher_monochrome, app.getPackageManager().getServiceInfo(
            new ComponentName(app, "com.plasticbuild.ripple.RippleTileService"), 0).icon);
        assertTrue(app.getDrawable(R.drawable.cts_launcher_monochrome) instanceof VectorDrawable);
    }
}
