package io.github.leset0ng.hyperpodsxl.hook;

import io.github.leset0ng.hyperpodsxl.protocol.Event;
import io.github.leset0ng.hyperpodsxl.protocol.SmartRoutingCodec;

/** Per-AACP-connection evidence. This observer never sends routing or takeover packets. */
final class MotionOwner {
    static final int DENY = 0, SINGLE = 1, LOCAL_MEDIA = 2;
    static final long MEDIA_FRESH_MS = 30_000L;
    private String soleDevice = "";
    private String source = "";
    private int state;
    private long sourceAt;
    private boolean peerBusy;

    synchronized void clear() {
        soleDevice = source = "";
        sourceAt = 0L;
        state = 0;
        peerBusy = false;
    }

    synchronized void observe(Event event, long now) {
        if (event instanceof Event.ConnectedDevices peers) {
            soleDevice = peers.getDevices().size() == 1 ? peers.getDevices().get(0).getMac() : "";
        } else if (event instanceof Event.AudioSource audio) {
            state = audio.getState();
            source = audio.getMac();
            sourceAt = now;
        } else if (event instanceof Event.SmartRouting peer) {
            // A peer announced itself. An old single-device list no longer proves exclusivity.
            soleDevice = "";
            Integer category = peer.getOtherDeviceAudioCategory();
            Integer score = peer.getAudioRoutingScore();
            if (peer.getHijackRequest() || peer.getSetOwnershipToFalse() || peer.getReverseBannerTapped()
                    || (category != null && category > SmartRoutingCodec.SCORE_IDLE)
                    || (score != null && score > SmartRoutingCodec.SCORE_IDLE)) {
                peerBusy = true;
                sourceAt = -1;
            } else if (Integer.valueOf(SmartRoutingCodec.SCORE_IDLE).equals(category)) {
                peerBusy = false;
            }
        }
    }

    private static boolean valid(String self) {
        return self != null && SmartRoutingCodec.INSTANCE.isValidMac(self)
            && !"02:00:00:00:00:00".equals(self) && !"00:00:00:00:00:00".equals(self)
            && !"FF:FF:FF:FF:FF:FF".equalsIgnoreCase(self);
    }

    synchronized boolean blocked(String self) {
        return state == 1 || (state != 0 && (!valid(self) || !self.equalsIgnoreCase(source)));
    }

    // An explicit idle report permits descriptor discovery, never an ownership claim.
    synchronized boolean sharedReady(String self, boolean playing) {
        return sourceAt > 0 && !peerBusy && (state == 0
                || (playing && state == 2 && !blocked(self)));
    }

    synchronized boolean mayStream(String self, Integer ownership, boolean playing, long now) {
        return localIdle(self,ownership) || (playing && state==2 && sourceAt>0
                && now>=sourceAt && now-sourceAt<=MEDIA_FRESH_MS && !peerBusy && !blocked(self));
    }

    synchronized boolean localIdle(String self, Integer ownership) {
        return !peerBusy && !blocked(self) && (Integer.valueOf(1).equals(ownership)
                || (ownership==null && single(self)));
    }

    synchronized boolean single(String self) {
        return !peerBusy && valid(self) && self.equalsIgnoreCase(soleDevice) && !blocked(self);
    }

    synchronized int permission(String self, Integer owns, boolean nativeSocket,
                                boolean localPlayback, long now) {
        if (peerBusy || !valid(self) || blocked(self) || (owns != null && owns != 0)) return DENY;
        if (single(self) && (owns != null || !nativeSocket)) return SINGLE;
        // A routed A2DP device alone does not establish that Android is the audio source.
        if (!localPlayback || state != 2 || sourceAt < 0 || now < sourceAt
                || now - sourceAt > MEDIA_FRESH_MS) return DENY;
        return LOCAL_MEDIA;
    }
}
