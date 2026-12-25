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
    private long releasedAt = -1;
    private boolean passiveCandidate;
    private boolean peerIdle;

    synchronized void reset() {
        cancelClaim();
        closing = false;
        acceptedAt = -1;
    }

    synchronized void cancelClaim() {
        requested = -1;
        cancelStandby();
    }

    synchronized void cancelStandby() {
        passiveCandidate = false;
        releasedAt = -1;
        peerIdle = false;
    }

    synchronized void peerIdle(boolean idle) {
        peerIdle = idle && (closing || releasedAt >= 0);
    }

    // One inbound A2DP attempt per confirmed release. Keep ownership, HFP and
    // volume gated. No timer or active reconnect, even if Android declines.
    synchronized boolean admitStandby(long now, boolean localIdle) {
        if (!peerIdle || !localIdle || releasedAt < 0 || now - releasedAt < MAX_WAIT_MS
                || now - releasedAt > 90_000L) return false;
        releasedAt = -1;
        return true;
    }

    synchronized boolean closing() { return closing; }

    synchronized boolean beginRelease() {
        cancelClaim();
        // A failed disconnect may itself trigger another peer-yield event.
        if (closing) return false;
        passiveCandidate = true;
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
        boolean passive = passiveCandidate && closing && requested < 0 && acceptedAt >= 0;
        boolean idle = peerIdle;
        reset();
        if (passive) {
            releasedAt = now;
            peerIdle = idle;
        }
        return reclaim ? (automatic ? AUTO : EXPLICIT) : NONE;
    }
}
