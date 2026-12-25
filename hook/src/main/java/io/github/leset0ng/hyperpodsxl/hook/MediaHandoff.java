package io.github.leset0ng.hyperpodsxl.hook;

/**
 * One bound A2DP link. A retired encoder must see a real disconnect before
 * another media claim can use that profile. HFP state never advances this fence.
 * Callbacks may race an explicit user disconnect on a Bluetooth binder thread.
 */
final class MediaHandoff {
    static final long MAX_WAIT_MS = 2400;
    private boolean closing;
    private boolean closeAccepted;
    private long requested = -1;
    private boolean automatic;

    synchronized void reset() {
        closing = closeAccepted = false;
        requested = -1;
    }

    synchronized void cancelClaim() { requested = -1; }
    synchronized boolean closing() { return closing; }

    synchronized boolean beginRelease() {
        requested = -1;
        boolean initiate = !closing || !closeAccepted;
        closing = true;
        return initiate;
    }

    synchronized void releaseResult(boolean accepted) {
        closeAccepted = accepted;
    }

    // Reissue only a rejected release, once per new user claim.
    synchronized boolean awaitClose(long now, boolean auto) {
        boolean fresh = requested < 0 || now - requested > MAX_WAIT_MS;
        if (fresh) requested = now;
        automatic = fresh ? auto : automatic && auto;
        return fresh && !closeAccepted;
    }

    static final int NONE = 0, AUTO = 1, EXPLICIT = 2;
    synchronized int disconnected(long now) {
        boolean reclaim = closing && requested >= 0 && now >= requested && now - requested <= MAX_WAIT_MS;
        reset();
        return reclaim ? (automatic ? AUTO : EXPLICIT) : NONE;
    }
}
