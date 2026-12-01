package com.plasticbuild.ripple;

import java.net.URI;
import java.net.URLEncoder;
import java.util.Locale;

/** User-entered browser destinations, not API connections or script templates. */
public final class CustomBrowserUrlPolicy {
    private CustomBrowserUrlPolicy() {}
    private static final String QUERY = "{query}";
    private static final String MARKER = "ripple-query-marker";

    public static String nameError(String name) {
        if (name == null || name.trim().isEmpty()) return "Enter a name.";
        if (name.trim().length() > 48) return "Use a name of 48 characters or fewer.";
        if (name.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT))
            return "Remove invisible or control characters from the name.";
        return null;
    }

    public static String urlError(String template) {
        if (template == null || template.trim().isEmpty()) return "Enter an HTTPS website address.";
        String value = template.trim();
        if (value.length() > 2048) return "Use a website address of 2,048 characters or fewer.";
        if (value.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c)))
            return "Remove spaces or line breaks from the website address.";
        if (value.indexOf(QUERY) != value.lastIndexOf(QUERY)) return "Use {query} at most once.";
        if (value.replace(QUERY, "").contains("{") || value.replace(QUERY, "").contains("}"))
            return "Only {query} is supported as a placeholder.";
        try {
            URI uri = new URI(value.replace(QUERY, MARKER));
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getHost().isEmpty()
                    || uri.isOpaque()) return "Use a complete HTTPS address, such as https://example.com/.";
            if (uri.getRawUserInfo() != null) return "Remove the username or password from the website address.";
            if (uri.getRawFragment() != null) return "Remove the #fragment from the website address.";
            if (uri.getPort() < -1 || uri.getPort() == 0 || uri.getPort() > 65535) return "Use a valid HTTPS port.";
            if (value.contains(QUERY) && uri.getRawAuthority().contains(MARKER))
                return "Put {query} in the search path or a query value, not the website address.";
            if (uri.getRawQuery() != null) for (String pair : uri.getRawQuery().split("&")) {
                String key = pair.split("=", 2)[0];
                if (value.contains(QUERY) && key.contains(MARKER)) return "Put {query} after a query parameter's = sign.";
            }
            return null;
        } catch (Exception invalid) { return "Enter a valid HTTPS address."; }
    }

    public static String searchUrl(String template, String query) {
        if (urlError(template) != null || query == null || query.length() > 16000) return null;
        try {
            String encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20");
            return template.trim().replace(QUERY, encoded);
        } catch (java.io.UnsupportedEncodingException impossible) { throw new AssertionError(impossible); }
    }

    /** Landing never sends OCR, a screenshot URL, or a fabricated search to the custom site. */
    public static String landingUrl(String template) { return searchUrl(template, ""); }

    public static String origin(String address) {
        try {
            URI uri = new URI(address);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getPort() < -1 || uri.getPort() == 0 || uri.getPort() > 65535) return null;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            int port = uri.getPort() == -1 ? 443 : uri.getPort();
            return "https://" + host + ":" + port;
        } catch (Exception invalid) { return null; }
    }

    public static boolean allowedImagePage(String template, String pageUrl) {
        String expected = origin(landingUrl(template));
        if (expected == null || !expected.equals(origin(pageUrl))) return false;
        try {
            String path = new URI(pageUrl).getPath();
            return path == null || !path.toLowerCase(Locale.ROOT).matches(".*(?:captcha|challenge|signin|login|consent|/sorry(?:/|$)).*");
        } catch (Exception invalid) { return false; }
    }
}
