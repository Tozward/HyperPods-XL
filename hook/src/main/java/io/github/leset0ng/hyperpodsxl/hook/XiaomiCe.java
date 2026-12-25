package io.github.leset0ng.hyperpodsxl.hook;

import android.content.SharedPreferences;
import android.os.Build;

// Match only the measured build and the current user-selected accessory.
final class XiaomiCe {
    static final String KEY = "xl_ce_restore_address";

    static boolean changed(String key) {
        return KEY.equals(key) || "model".equals(key);
    }

    static boolean eligible(String device, String build, String model, String address, String opted,
                            boolean avrcp) {
        return avrcp && "shennong".equals(device) && "OS4.0.2.0.XNBCNXM".equals(build)
            && "A3065".equals(model) && address != null && address.length() == 17
            && address.equals(opted);
    }

    static void refresh(SharedPreferences prefs, String address, boolean avrcp) {
        if (!"shennong".equals(Build.DEVICE)) return;
        boolean request = false;
        try {
            request = eligible(Build.DEVICE, Build.VERSION.INCREMENTAL, prefs.getString("model", ""),
                address, prefs.getString(KEY, ""), avrcp);
        } catch (RuntimeException ignored) { /* defaults to the unmodified path */ }
        BluetoothAudioNative.setCeRestore(request);
    }
}
