package io.github.leset0ng.hyperpodsxl.hook;

import java.util.List;
import java.util.Map;

/** AirPods Pro 3 PPE configuration, distinct from environmental noise reduction.
 * Values describe the last report, never proof of acoustic attenuation. */
public final class HearingProtection {
    public static final int TOGGLE = 0x37;
    public static final int LIMIT = 0x38;
    public static final int MODE = 0x0d;
    public static final int ENVIRONMENT = 257;
    private HearingProtection() {}

    public static boolean supported(String model) {
        return "A3063".equals(model) || "A3064".equals(model) || "A3065".equals(model);
    }

    // Hub snapshots use int[], the app consumes List<Integer>. Accept only a
    // single value or the same value with zero padding, never a future format.
    public static int value(Object field) {
        if (field instanceof int[] a) {
            if (a.length < 1 || a.length > 4) return -1;
            for (int i=1;i<a.length;i++) if (a[i]!=0) return -1;
            return a[0];
        }
        if (!(field instanceof List<?> a) || a.isEmpty() || a.size()>4 ||
                !(a.get(0) instanceof Integer first)) return -1;
        for (int i=1;i<a.size();i++) if (!Integer.valueOf(0).equals(a.get(i))) return -1;
        return first;
    }

    public static boolean visible(Map<?,?> controls, String model, boolean connected) {
        if (!connected || !supported(model) || controls==null) return false;
        int state=value(controls.get(TOGGLE));
        return state==1 || state==2;
    }

    public static boolean canSend(Map<?,?> controls, String model, boolean connected, List<?> target) {
        int v=value(target);
        return target!=null && visible(controls,model,connected) && target.size()==1 && (v==1 || v==2)
                && v!=value(controls.get(TOGGLE));
    }

    public static void clearReports(Map<?,?> controls) {
        controls.remove(TOGGLE);
        controls.remove(LIMIT);
    }

    public enum Status { DISABLED, MODE_OFF, ENVIRONMENT_OFF, UNKNOWN, CONFIGURED }
    public static Status status(Map<?,?> controls) {
        int toggle=value(controls.get(TOGGLE));
        if (toggle==2) return Status.DISABLED;
        if (toggle!=1) return Status.UNKNOWN;
        int mode=value(controls.get(MODE));
        if (mode==1) return Status.MODE_OFF;
        if (mode==3 || mode==4) {
            int env=value(controls.get(ENVIRONMENT));
            if (env==2) return Status.ENVIRONMENT_OFF;
            if (env!=1) return Status.UNKNOWN;
        } else if (mode!=2) return Status.UNKNOWN;
        return value(controls.get(LIMIT))==82 ? Status.CONFIGURED : Status.UNKNOWN;
    }
}
