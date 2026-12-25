package io.github.leset0ng.hyperpodsxl.hook;

/**
 * A classic link can be evicted by the accessory before the new peer has even
 * opened AACP. Only a previously connected profile can earn one delayed retry.
 * A retry by itself never earns another retry.
 */
final class PeerHandoffRecovery {
    static final long SETTLE_MS = 2400;
    private static final long MAX_DELAY_MS = 5000;
    private static final long REARM_MS = 60000;
    private long generation;
    private long pendingAt = -1;
    private long lastAttempt = -1;
    private boolean connected;

    synchronized void cancel() {
        generation++;
        pendingAt = -1;
        connected = false;
    }

    synchronized void connected() {
        cancel();
        connected = true;
    }

    synchronized long link(int status, int transport, int state, int reason, long now) {
        if (transport != 1 || status != 0) return -1; // BR/EDR only
        boolean hadProfile = connected;
        cancel();
        if (state != 1 || reason != 0x14 || !hadProfile) return -1;
        if (lastAttempt >= 0 && now - lastAttempt < REARM_MS) return -1;
        pendingAt = now;
        return generation;
    }

    synchronized boolean take(long token, long now) {
        if (pendingAt < 0 || token != generation) return false;
        long age = now - pendingAt;
        cancel();
        if (age < SETTLE_MS || age > MAX_DELAY_MS) return false;
        lastAttempt = now;
        return true;
    }
}
