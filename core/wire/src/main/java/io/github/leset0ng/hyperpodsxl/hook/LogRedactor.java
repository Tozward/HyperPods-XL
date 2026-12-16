package io.github.leset0ng.hyperpodsxl.hook;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Shared by the app and scoped hosts, before a record enters any log buffer. */
public final class LogRedactor {
    private static final Pattern ADDRESS = Pattern.compile("(?i)(?<![0-9a-f])(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}(?![0-9a-f])");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)((?<![a-z0-9_])(?:irk|enc(?:ryption)?[_ -]?key|enc|identity[_ -]?key|link[_ -]?key|serial(?:[_ -]?number)?|password|token)[\\\"']?\\s*[:=]\\s*)"
            + "(\\\"[^\\\"\\r\\n]*\\\"|'[^'\\r\\n]*'|\\[[^\\]\\r\\n]*\\]|(?:[0-9a-f]{2}[ ,:-]+){7,}[0-9a-f]{2}|[^\\s,;}\\]]+)");
    private static final Pattern LONG_HEX = Pattern.compile("(?i)(?<![0-9a-f])[0-9a-f]{32,}(?![0-9a-f])");

    private LogRedactor() { }

    public static String redact(String text) {
        if (text == null || text.isEmpty()) return "";
        String clean = text;
        if (mayContainSecret(clean)) {
            clean = SECRET.matcher(clean).replaceAll("$1[REDACTED]");
        }
        if (mayContainAddress(clean)) {
            clean = ADDRESS.matcher(clean).replaceAll("[DEVICE_ADDRESS]");
        }
        if (mayContainLongHex(clean)) {
            clean = LONG_HEX.matcher(clean).replaceAll("[REDACTED_HEX]");
        }
        return clean;
    }

    private static boolean mayContainSecret(String s) {
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c == ':' || c == '=') return true;
        }
        return false;
    }

    private static boolean mayContainAddress(String s) {
        int len = s.length();
        if (len < 17) return false;
        int seps = 0;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if ((c == ':' || c == '-') && ++seps >= 5) return true;
        }
        return false;
    }

    private static boolean mayContainLongHex(String s) {
        int len = s.length();
        if (len < 32) return false;
        int run = 0;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (hex) {
                if (++run >= 32) return true;
            } else {
                run = 0;
            }
        }
        return false;
    }

    /** Keep valid UTF-8 when enforcing both disk and Binder payload limits. */
    public static String limitUtf8(String text, int maxBytes) {
        if (text.length() <= maxBytes / 3) return text;
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) return text;
        int end = Math.min(maxBytes, bytes.length);
        while (end > 0 && (bytes[end] & 0xc0) == 0x80) end--;
        return new String(bytes, 0, end, StandardCharsets.UTF_8);
    }
}
