package com.plasticbuild.ripple;

import java.net.URI;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Small, local denylist. No telemetry, remote configuration or claim of Brave Shields parity. */
public final class HostRules {
    private static final Set<String> BLOCKED = new HashSet<String>(Arrays.asList(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "google-analytics.com", "analytics.google.com", "googletagmanager.com",
        "googletagservices.com", "adservice.google.com", "adservice.google.co.uk",
        "adsystem.com", "amazon-adsystem.com", "adsrvr.org", "adnxs.com",
        "ads-twitter.com", "ads.linkedin.com", "analytics.twitter.com",
        "connect.facebook.net", "pixel.facebook.com", "bat.bing.com",
        "clarity.ms", "hotjar.com", "hotjar.io", "fullstory.com",
        "mouseflow.com", "segment.io", "segment.com", "mixpanel.com",
        "amplitude.com", "scorecardresearch.com", "quantserve.com",
        "outbrain.com", "taboola.com", "criteo.com", "criteo.net",
        "pubmatic.com", "rubiconproject.com", "openx.net", "casalemedia.com",
        "smartadserver.com", "adform.net", "demdex.net", "everesttech.net",
        "rlcdn.com", "bluekai.com", "mathtag.com", "moatads.com"
    ));

    public static boolean blocked(String url) {
        try {
            URI uri = new URI(url);
            String host = uri.getHost();
            if (host == null) return false;
            host = host.toLowerCase(Locale.ROOT);
            while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
            while (!host.isEmpty()) {
                if (BLOCKED.contains(host)) return true;
                int dot = host.indexOf('.');
                if (dot < 0) break;
                host = host.substring(dot + 1);
            }
        } catch (Exception ignored) { }
        return false;
    }
}
