package io.github.leset0ng.hyperpodsxl.hook;

/** One in-flight menu selection, shared by all open details for the bound headset.
 * Main-thread only. The hub remains the sole source of the displayed mode. */
final class PanelSpatialRequest {
    static final long TIMEOUT_MS = 8_000L;
    final String address;
    final int target;
    private final long started;
    private boolean sawPending;

    PanelSpatialRequest(String address, int target, long started) {
        this.address = address;
        this.target = target;
        this.started = started;
    }

    boolean waiting(String bound, boolean available, int mode, boolean pending, long now) {
        if (!available || !address.equalsIgnoreCase(bound) || now - started >= TIMEOUT_MS) return false;
        // Pending can include an intermediate Fixed state. Only settle after
        // the operation finishes. A short operation can skip the busy broadcast.
        if (pending) {
            sawPending = true;
            return true;
        }
        return !sawPending && mode != target;
    }
}
