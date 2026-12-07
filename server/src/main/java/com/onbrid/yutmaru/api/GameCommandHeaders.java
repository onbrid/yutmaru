package com.onbrid.yutmaru.api;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Optional paired concurrency headers for a single local-process game command. */
public record GameCommandHeaders(String idempotencyKey, long expectedVersion) {
    private static final Pattern ETAG = Pattern.compile("\\\"v([0-9]+)\\\"");

    public static GameCommandHeaders parse(String key, String ifMatch) {
        if (key == null && ifMatch == null) return null;
        if (key == null || ifMatch == null) {
            throw new IllegalArgumentException("Idempotency-Key and If-Match must be supplied together");
        }
        if (key.isEmpty() || key.length() > 80 || !isAscii(key)) {
            throw new IllegalArgumentException("Idempotency-Key must contain 1 to 80 ASCII bytes");
        }
        Matcher matcher = ETAG.matcher(ifMatch);
        if (!matcher.matches()) throw new IllegalArgumentException("If-Match must use the format \"v<version>\"");
        try {
            return new GameCommandHeaders(key, Long.parseLong(matcher.group(1)));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("If-Match version is out of range");
        }
    }

    private static boolean isAscii(String value) {
        for (int i = 0; i < value.length(); i++) if (value.charAt(i) < 0x21 || value.charAt(i) > 0x7e) return false;
        return true;
    }
}
