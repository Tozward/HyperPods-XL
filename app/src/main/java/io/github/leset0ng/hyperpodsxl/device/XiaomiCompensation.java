package io.github.leset0ng.hyperpodsxl.device;

import android.content.SharedPreferences;
import java.util.regex.Pattern;

/** Stores a request in XL configuration only. The audio host checks the active route separately. */
public final class XiaomiCompensation {
    private XiaomiCompensation() {}
    private static final String KEY = "xl_ce_restore_address";
    private static final Pattern MAC = Pattern.compile("(?i)(?:[0-9a-f]{2}:){5}[0-9a-f]{2}");

    public static boolean eligible(String device, String rom, String model, String address, boolean connected) {
        return connected && "OS4.0.2.0.XNBCNXM".equals(rom) && "shennong".equals(device) && "A3065".equals(model)
                && address != null && MAC.matcher(address).matches()
                && !"00:00:00:00:00:00".equals(address) && !"02:00:00:00:00:00".equals(address);
    }

    public static boolean checked(SharedPreferences p, String address) {
        try {
            return p != null && address != null && !address.isEmpty()
                    && address.equalsIgnoreCase(p.getString(KEY, ""));
        } catch (RuntimeException e) {
            return false;
        }
    }

    public static boolean save(SharedPreferences p, String device, String rom, String model, String address,
                               boolean connected, String expected, boolean enable) {
        if (p == null || !eligible(device, rom, model, address, connected) || !address.equals(expected)) return false;
        try {
            String old = p.getString(KEY, "");
            if (enable && !address.equalsIgnoreCase(p.getString("address", ""))) return false;
            if (!enable && !address.equalsIgnoreCase(old)) return false;
            if (enable && address.equalsIgnoreCase(old)) return false;
            if (p.edit().putString(KEY, enable ? address : "").commit()) return true;
            // RemotePreferences mutates the local map before a failed remote commit.
            p.edit().putString(KEY, old).apply();
        } catch (RuntimeException ignored) {}
        return false;
    }
}
