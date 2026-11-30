package com.plasticbuild.ripple;

import android.app.Activity;
import android.content.Intent;
import android.view.View;
import android.widget.Button;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class DonationViewTest {
    @Test public void configuredPortalOpensUsingDefaultBrowserWithoutPaymentAction() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        DonationView view = new DonationView(activity);
        Button button = (Button) view.getChildAt(0);
        assertTrue(button.isEnabled());
        assertTrue(button.hasOnClickListeners());
        assertEquals(View.GONE, view.getChildAt(1).getVisibility());
        button.performClick();
        Intent opened = Shadow.<ShadowActivity>extract(activity).getNextStartedActivity();
        assertNotNull(opened);
        assertEquals(Intent.ACTION_VIEW, opened.getAction());
        assertTrue(opened.hasCategory(Intent.CATEGORY_BROWSABLE));
        assertEquals("https://ko-fi.com/plasticbuild", opened.getDataString());
        assertNull(opened.getPackage());
        assertNull(opened.getComponent());
        assertNull(DonationView.destination(""));
        assertNull(DonationView.destination("javascript:alert(1)"));
        activity.finish();
    }
}
