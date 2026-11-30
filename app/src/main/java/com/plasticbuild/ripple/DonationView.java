package com.plasticbuild.ripple;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import com.plasticbuild.ripple.R;

/** Main-page donation entry. Configure donation_url when a destination is available. */
public final class DonationView extends LinearLayout {
    private final Button donate;
    private final TextView status;

    public DonationView(Context context) {
        super(context);
        setOrientation(VERTICAL);
        donate = new Button(context);
        donate.setText("Donate");
        donate.setAllCaps(false);
        addView(donate, new LayoutParams(LayoutParams.MATCH_PARENT, Math.round(52 * getResources().getDisplayMetrics().density)));
        status = new TextView(context);
        status.setText("Coming soon");
        status.setGravity(Gravity.CENTER);
        status.setPadding(0, Math.round(8 * getResources().getDisplayMetrics().density), 0, 0);
        addView(status, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        refresh();
    }

    static Uri destination(String value) {
        Uri uri = Uri.parse(value.trim());
        return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && !uri.getHost().isEmpty() ? uri : null;
    }

    public void refresh() {
        Uri link = destination(getResources().getString(R.string.donation_url));
        int text = ThemeSupport.text(getContext());
        donate.setBackground(ThemeSupport.glassDrawable(getContext()));
        donate.setTextColor(link == null ? (text & 0x00ffffff) | 0x99000000 : text);
        status.setTextColor((text & 0x00ffffff) | 0x99000000);
        status.setVisibility(link == null ? View.VISIBLE : View.GONE);
        donate.setEnabled(link != null);
        donate.setOnClickListener(link == null ? null : view -> {
            try {
                getContext().startActivity(new Intent(Intent.ACTION_VIEW, link).addCategory(Intent.CATEGORY_BROWSABLE));
            } catch (ActivityNotFoundException e) {
                Toast.makeText(getContext(), "No browser available", Toast.LENGTH_SHORT).show();
            }
        });
    }
}
