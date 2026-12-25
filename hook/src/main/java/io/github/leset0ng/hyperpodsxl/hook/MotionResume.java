package io.github.leset0ng.hyperpodsxl.hook;

/** One confirmed service for the next fixed-to-tracked transition only.
 * Never persists the address, orientation, ownership, or calibration to disk. */
final class MotionResume {
    static final int FIRST_SAMPLE_MS = 350;
    // One token per successful subscription. A packet waiting on motionLock must
    // still belong to the exact same attempt when it reaches the decoder.
    static final class Attempt {
        final int service;
        private final boolean quick;
        private volatile boolean confirmed;

        Attempt(int service, boolean quick) {
            this.service = service;
            this.quick = quick;
        }

        boolean accept(Attempt atArrival, int reported) {
            if (atArrival != this) return false;
            if (reported == service) {
                if (!confirmed) confirmed = true;
                return true;
            }
            // Legacy frames without service metadata can never confirm a cache hit.
            return reported == -1 && (!quick || confirmed);
        }
    }

    private String address;
    private int service = -1;

    synchronized void clear() { address = null; service = -1; }
    synchronized void save(String device, Attempt attempt, boolean stopped, boolean ownershipChanged) {
        clear();
        if (!stopped || ownershipChanged || attempt == null || !attempt.confirmed) return;
        if (device == null || device.isEmpty() || attempt.service < 1 || attempt.service > 255) return;
        address = device;
        service = attempt.service;
    }
    synchronized int consume(String device, boolean tracking, boolean fixed, Integer owner) {
        int candidate = tracking && fixed && address != null && address.equals(device)
                && !Integer.valueOf(0).equals(owner) ? service : -1;
        clear();
        return candidate;
    }
}
