package io.github.leset0ng.hyperpodsxl.hook;

/**
 * One bound A2DP link. A retired encoder must see a real disconnect before
 * another media claim can use that profile. HFP state never advances this fence.
 * Callbacks may race an explicit user disconnect on a Bluetooth binder thread.
 */
final class MediaHandoff {
    static final long MAX_WAIT_MS = 2400;
    private boolean closing;
    private long acceptedAt = -1;
    private long requested = -1;
    private boolean automatic;

    synchronized void reset() {
        closing = false;
        acceptedAt = -1;
        requested = -1;
    }

    synchronized void cancelClaim() { requested = -1; }
    synchronized boolean closing() { return closing; }

    synchronized boolean beginRelease() {
        requested = -1;
        // A failed disconnect may itself trigger another peer-yield event.
        if (closing) return false;
        closing = true;
        return true;
    }

    synchronized void releaseResult(boolean accepted, long now) {
        if (closing) acceptedAt = accepted ? now : -1;
    }

    // DISCONNECTING -> CONNECTED aborted a release. Don't replay the stale claim.
    synchronized void releaseAborted() {
        acceptedAt = requested = -1;
    }

    // A successful binder return is not a disconnect. Only a fresh claim can
    // reissue a rejected or stalled release. No timer reopens the old stream.
    synchronized boolean awaitClose(long now, boolean auto) {
        boolean fresh = requested < 0 || now - requested > MAX_WAIT_MS;
        if (fresh) requested = now;
        automatic = fresh ? auto : automatic && auto;
        return fresh && (acceptedAt < 0 || now - acceptedAt > MAX_WAIT_MS);
    }

    static final int NONE = 0, AUTO = 1, EXPLICIT = 2;
    synchronized int disconnected(long now) {
        boolean reclaim = closing && requested >= 0 && now >= requested && now - requested <= MAX_WAIT_MS;
        reset();
        return reclaim ? (automatic ? AUTO : EXPLICIT) : NONE;
    }
}
