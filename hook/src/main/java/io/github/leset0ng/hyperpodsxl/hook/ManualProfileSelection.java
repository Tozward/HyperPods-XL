package io.github.leset0ng.hyperpodsxl.hook;

/** Only an already-playing remote source can coexist with a newly selected local route.
 * A user selection never initiates a takeover, suppresses a call or changes a profile policy.
 * Owned by the Smart Routing main looper. */
final class ManualProfileSelection {
    static final String ACTION = "io.github.leset0ng.hyperpodsxl.UI_PROFILE_CONNECT";
    static final long MAX_CONNECT_MS = 8000;
    private String remoteMedia = "";
    private String selected = "";
    private long requestedAt;
    private boolean connected;

    static boolean trustedUi(String name, int uid, int callingUid, int packageUid) {
        return uid > 0 && uid == callingUid && uid == packageUid &&
            ("com.android.settings".equals(name) || "com.android.systemui".equals(name));
    }

    void source(String peer, boolean remoteMusic) {
        String next = remoteMusic && peer != null ? peer : "";
        if (!remoteMedia.equalsIgnoreCase(next)) clear();
        remoteMedia = next;
    }

    void clear() {
        selected = "";
        connected = false;
    }

    void request(String address, long at, long now) {
        clear();
        if (remoteMedia.isEmpty() || address == null || address.isEmpty() ||
                at <= 0 || now < at || now - at >= MAX_CONNECT_MS) return;
        requestedAt = at;
        selected = address;
    }

    boolean keep(String bound, long now, boolean localPlaying, boolean owned, boolean reverse) {
        if (selected.isEmpty()) return false;
        if (!selected.equalsIgnoreCase(bound) || now < requestedAt || localPlaying || owned || reverse ||
                (!connected && now - requestedAt >= MAX_CONNECT_MS)) {
            clear();
            return false;
        }
        connected = true;
        return true;
    }
}
