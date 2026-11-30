package com.plasticbuild.ripple;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class OverlayDefaultsTest {
    private Context context;
    private SharedPreferences prefs;

    @Before public void resetPreferences() {
        context = RuntimeEnvironment.getApplication();
        prefs = OverlayRules.prefs(context);
        prefs.edit().clear().commit();
    }

    @Test public void freshInstallPersistsBottomCenterWithFullDisplayReferences() throws Exception {
        DisplayMetrics display = ActivationDisplays.currentMetrics(context);
        String raw = OverlayRules.load(context, prefs);
        JSONObject config = new JSONObject(raw);
        JSONObject segment = config.getJSONArray("segments").getJSONObject(0);
        assertArrayEquals(java.util.Arrays.copyOf(OverlayRules.newOverlayGeometry(context),4),
                new int[] {segment.getInt("width"), segment.getInt("height"), segment.getInt("xOffset"), segment.getInt("yOffset")});
        assertEquals(display.widthPixels, segment.getInt("ruleReferenceWidth"));
        assertEquals(display.heightPixels, segment.getInt("ruleReferenceHeight"));
        assertEquals(Math.min(display.heightPixels, Math.round(40 * display.density)), segment.getInt("height"));
        assertEquals("CTS_AUTO", segment.getJSONObject("gestures").getString("LONG_PRESS"));
        assertEquals(0, segment.getInt("targetScreen"));
        assertEquals(0, segment.getInt("targetOrientation"));
        assertFalse(config.getBoolean("isVisible"));
        assertTrue(config.getBoolean("isEnabled"));
        assertEquals(raw, prefs.getString("overlay_config", null));
        assertEquals(raw, OverlayRules.load(context, prefs));
    }

    @Test public void missingConfigWithCompletedMigrationFlagsStillInitializes() throws Exception {
        prefs.edit().putBoolean("overlay_rules_v19", true).putBoolean("overlay_always_enabled_v26", true).commit();
        JSONObject segment = new JSONObject(OverlayRules.load(context, prefs)).getJSONArray("segments").getJSONObject(0);
        DisplayMetrics display = ActivationDisplays.currentMetrics(context);
        assertEquals(display.heightPixels, segment.getInt("yOffset") + segment.getInt("height"));
        assertNotNull(prefs.getString("overlay_config", null));
    }

    @Test public void upgradesKeepCustomizedGeometryAndGestures() throws Exception {
        JSONObject segment = new JSONObject().put("width", 217).put("height", 49).put("xOffset", 31).put("yOffset", 42)
                .put("targetScreen", 2).put("targetOrientation", 1).put("customName", "My inner screen")
                .put("ruleReferenceWidth", 900).put("ruleReferenceHeight", 1600)
                .put("gestures", new JSONObject().put("DOUBLE_TAP", "CTS_AUTO"));
        JSONObject saved = new JSONObject().put("segments", new JSONArray().put(segment));
        prefs.edit().putString("overlay_config", saved.toString()).commit();
        JSONObject actual = new JSONObject(OverlayRules.load(context, prefs)).getJSONArray("segments").getJSONObject(0);
        for (String key : new String[] {"width", "height", "xOffset", "yOffset", "targetScreen", "targetOrientation", "ruleReferenceWidth", "ruleReferenceHeight"})
            assertEquals(key, segment.getInt(key), actual.getInt(key));
        assertEquals("My inner screen", actual.getString("customName"));
        assertEquals(segment.getJSONObject("gestures").toString(), actual.getJSONObject("gestures").toString());
        String migrated = prefs.getString("overlay_config", null);
        assertEquals(migrated, OverlayRules.load(context, prefs));
    }

    @Test public void userEditedFirstDefaultIsNotRepositionedOnNextLoad() throws Exception {
        JSONObject config = new JSONObject(OverlayRules.load(context, prefs));
        config.getJSONArray("segments").getJSONObject(0).put("xOffset", 27).put("yOffset", 38);
        OverlayRules.saveCurrent(context, config.toString());
        String saved = prefs.getString("overlay_config", null);
        assertEquals(saved, OverlayRules.load(context, prefs));
    }

    @Test public void intentionallyEmptyOverlaysRemainEmpty() throws Exception {
        prefs.edit().putString("overlay_config", new JSONObject().put("segments", new JSONArray()).toString()).commit();
        assertEquals(0, new JSONObject(OverlayRules.load(context, prefs)).getJSONArray("segments").length());
    }

    @Test public void geometryIsCenteredBottomFlushAndClampedAtEveryDensity() {
        int[][] displays = {{1080, 2400}, {2400, 1080}, {2160, 1800}, {1, 1}, {77, 19}};
        for (int[] display : displays) for (float density : new float[] {1f, 2.625f, 4f, Float.NaN, 0f}) {
            int[] area = OverlayDefaults.bottomCenter(display[0], display[1], density);
            assertTrue(area[0] > 0 && area[0] <= display[0]);
            assertTrue(area[1] > 0 && area[1] <= display[1]);
            float scale = Float.isFinite(density) && density > 0 ? density : 1f;
            assertEquals(Math.min(display[1], Math.round(40 * scale)), area[1]);
            assertEquals(display[0] / 2f, area[2] + area[0] / 2f, .5f);
            assertEquals(display[1], area[3] + area[1]);
        }
        assertArrayEquals(new int[] {1, 1, 0, 0}, OverlayDefaults.bottomCenter(0, -10, Float.POSITIVE_INFINITY));
    }

    @Test public void savedDefaultStaysBottomCenteredWhenDisplayRotatesOrUnfolds() {
        int[] initial = OverlayDefaults.bottomCenter(1080, 2400, 3f);
        for (int[] display : new int[][] {{2400, 1080}, {2160, 1800}, {1800, 2160}, {1080, 2400}}) {
            WindowManager.LayoutParams geometry = new WindowManager.LayoutParams();
            geometry.width = initial[0]; geometry.height = initial[1]; geometry.x = initial[2]; geometry.y = initial[3];
            ActivationDisplays.fit(geometry, 1080, 2400, display[0], display[1]);
            assertEquals(display[0] / 2f, geometry.x + geometry.width / 2f, 1f);
            assertEquals(display[1], geometry.y + geometry.height, 1);
        }
    }

    @Test public void maximumVerticalPositionReachesPhysicalBottomForEveryScreenProfile() {
        for (int[] display : new int[][] {{1080, 2400}, {2400, 1080}, {2160, 1800}, {1800, 2160}}) {
            WindowManager.LayoutParams geometry = new WindowManager.LayoutParams();
            geometry.width = 252; geometry.height = 84; geometry.x = 414;
            // The editor allows the maximum screen-height coordinate. Fit keeps the
            // whole activation target visible with its bottom flush to the display.
            geometry.y = 2400;
            ActivationDisplays.fit(geometry, 1080, 2400, display[0], display[1]);
            assertEquals(display[1], geometry.y + geometry.height);
            assertTrue(geometry.height > 0);
            assertTrue(geometry.y >= 0);
        }
    }

    @Test public void savedBottomPlacementIsNotChangedByLoadingOrEditingOtherSettings() throws Exception {
        JSONObject config = new JSONObject(OverlayRules.load(context, prefs));
        JSONObject segment = config.getJSONArray("segments").getJSONObject(0);
        int y = segment.getInt("yOffset"), height = segment.getInt("height");
        segment.put("customName", "Bottom navigation").put("toolbarWidthDp", 600);
        OverlayRules.saveCurrent(context, config.toString());
        JSONObject restored = new JSONObject(OverlayRules.load(context, prefs)).getJSONArray("segments").getJSONObject(0);
        assertEquals(y, restored.getInt("yOffset"));
        assertEquals(height, restored.getInt("height"));
        assertEquals(ActivationDisplays.currentMetrics(context).heightPixels, y + height);
    }

    @Test public void addingAnotherOverlayUsesBottomCenterWithoutMovingExistingOnes() {
        com.plasticbuild.ripple.data.OverlayConfigurationManager manager = new com.plasticbuild.ripple.data.OverlayConfigurationManager(context);
        String saved = OverlayRules.load(context,prefs);
        com.plasticbuild.ripple.data.OverlaySegment added = manager.newSegment();
        DisplayMetrics display = ActivationDisplays.currentMetrics(context);
        assertEquals(display.widthPixels/2f,added.getXOffset()+added.getWidth()/2f,.5f);
        assertEquals(display.heightPixels,added.getYOffset()+added.getHeight());
        assertEquals(display.widthPixels,added.getRuleReferenceWidth());
        assertEquals(display.heightPixels,added.getRuleReferenceHeight());
        assertEquals(com.plasticbuild.ripple.data.ActionType.CTS_AUTO,added.getGestures().get(com.plasticbuild.ripple.data.GestureType.LONG_PRESS));
        assertEquals(saved,OverlayRules.load(context,prefs));
        assertTrue(added.getWidth()>=Math.min(display.widthPixels,Math.round(128*display.density)));
        assertEquals(Math.min(display.heightPixels, Math.round(40 * display.density)), added.getHeight());
    }

    @Test public void resetUsesSameSixtyDpBottomCenteredGeometryAsAddingAnOverlay() {
        com.plasticbuild.ripple.data.OverlayConfigurationManager manager = new com.plasticbuild.ripple.data.OverlayConfigurationManager(context);
        manager.saveConfig(new com.plasticbuild.ripple.data.OverlayConfig(false, false, false, -1,
                java.util.Collections.emptyList()));
        manager.resetConfig();
        com.plasticbuild.ripple.data.OverlaySegment reset = manager.getConfig().getSegments().get(0);
        assertArrayEquals(java.util.Arrays.copyOf(OverlayRules.newOverlayGeometry(context), 4),
                new int[] { reset.getWidth(), reset.getHeight(), reset.getXOffset(), reset.getYOffset() });
        assertEquals(ActivationDisplays.currentMetrics(context).heightPixels, reset.getYOffset() + reset.getHeight());
    }

    @Test public void importedMissingHeightUsesSixtyDpWithoutChangingExplicitGeometry() throws Exception {
        JSONObject segment = new JSONObject().put("width", 217).put("xOffset", 31).put("yOffset", 42);
        prefs.edit().putString("overlay_config", new JSONObject().put("segments", new JSONArray().put(segment)).toString()).commit();
        com.plasticbuild.ripple.data.OverlaySegment restored = new com.plasticbuild.ripple.data.OverlayConfigurationManager(context).getConfig().getSegments().get(0);
        DisplayMetrics display = ActivationDisplays.currentMetrics(context);
        assertEquals(Math.min(display.heightPixels, Math.round(40 * display.density)), restored.getHeight());
        assertEquals(217, restored.getWidth());
        assertEquals(31, restored.getXOffset());
        assertEquals(42, restored.getYOffset());
    }
}
